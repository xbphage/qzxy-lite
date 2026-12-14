package com.qzxy.lite.ble

import com.qzxy.lite.core.hexToByteArray
import com.qzxy.lite.core.toHexString

/**
 * 趣智校园 脱机水表/蓝牙水表 BLE 协议编解码器。
 *
 * 协议分两层：
 * 1. 外层封包：以 '#' (0x23) 开头，以 '\n' (0x0A) 结尾，中间为内层二进制字节的 Hex ASCII 文本（小写）；
 * 2. 内层协议：
 *    - Byte 0: 0x60 (帧头标识，96)
 *    - Byte 1-2: 长度（Big Endian）= payload.length + 3
 *    - Byte 3: 方向/来源（0x80: 下发/主机 -> 从机；0x81: 上报/从机 -> 主机）
 *    - Byte 4: 命令字 Cmd
 *    - Byte 5: 子命令/序号（通常为 0x00）
 *    - Byte 6..N-3: 载荷数据 Payload
 *    - Byte N-2: 校验和 Checksum = (0x80 + cmd + sub + sum(payload)) & 0xFF
 *    - Byte N-1: 0x16 (帧尾标识，22)
 */
object BleFrameCodec {

    const val CMD_QUERY_DEVICE = 0x23      // 35: 查询设备状态/随机数/参数
    const val CMD_DOWN_RATE = 0x21         // 33: 下发费率开阀
    const val CMD_CLOSE_VALVE = 0x22       // 34: 结束消费关阀
    const val CMD_COLLECT_DATA = 0x85      // 133: 采集水表未上传消费数据
    const val CMD_CONFIRM_STORAGE = 0x86   // 134: 确认水表记录已入库

    const val STATUS_SUCCESS = 0x80.toByte()

    /**
     * 编码发送命令帧为外层 ASCII 字节流（形如 `#60000480230000a316\n`）。
     */
    fun encodeCommand(cmd: Int, payload: ByteArray = byteArrayOf(0x00)): ByteArray {
        val payloadLen = payload.size
        val totalLen = payloadLen + 3
        val inner = ByteArray(payloadLen + 8)
        inner[0] = 0x60.toByte()
        inner[1] = ((totalLen shr 8) and 0xFF).toByte()
        inner[2] = (totalLen and 0xFF).toByte()
        inner[3] = 0x80.toByte()
        inner[4] = (cmd and 0xFF).toByte()
        inner[5] = 0x00.toByte()

        var chkSum = (0x80 + cmd + 0x00)
        for (i in payload.indices) {
            inner[6 + i] = payload[i]
            chkSum += (payload[i].toInt() and 0xFF)
        }

        inner[inner.size - 2] = (chkSum and 0xFF).toByte()
        inner[inner.size - 1] = 0x16.toByte()

        val hexStr = inner.toHexString(uppercase = false)
        val outer = "#$hexStr\n"
        return outer.toByteArray(Charsets.US_ASCII)
    }

    /**
     * 构建确认水表存储命令 (Cmd 0x86)。
     */
    fun encodeConfirmStorage(
        consumeDateHex: String,
        projectId: Int,
        accountId: Int,
        deviceId: Int,
        recordIndex: Int,
    ): ByteArray {
        val payload = ByteArray(22)
        // 1. 日期 hex 6 字节 (如 26 11 23 22 50 41)
        val dateBytes = hexStringToByteArray(consumeDateHex)
        System.arraycopy(dateBytes, 0, payload, 0, minOf(6, dateBytes.size))

        // 2. projectId (4 字节 Big Endian)
        writeInt32(payload, 6, projectId)

        // 3. accountId (4 字节)
        writeInt32(payload, 10, accountId)

        // 4. deviceId (4 字节)
        writeInt32(payload, 14, deviceId)

        // 5. recordIndex (4 字节)
        writeInt32(payload, 18, recordIndex)

        return encodeCommand(CMD_CONFIRM_STORAGE, payload)
    }

    /**
     * 解码内层帧。
     */
    fun decodeFrame(asciiString: String): DecodedFrame? {
        val trimmed = asciiString.trim().removePrefix("#").removeSuffix("\n").trim()
        if (trimmed.length < 16) return null
        val raw = try {
            hexStringToByteArray(trimmed)
        } catch (e: Exception) {
            return null
        }
        if (raw.size < 8) return null
        if (raw[0] != 0x60.toByte() || raw[raw.size - 1] != 0x16.toByte()) return null

        val totalLen = ((raw[1].toInt() and 0xFF) shl 8) or (raw[2].toInt() and 0xFF)
        val direction = raw[3].toInt() and 0xFF
        val cmd = raw[4].toInt() and 0xFF
        val sub = raw[5].toInt() and 0xFF
        val payloadLen = totalLen - 3
        if (payloadLen < 0 || payloadLen + 8 > raw.size) return null

        val payload = ByteArray(payloadLen)
        System.arraycopy(raw, 6, payload, 0, payloadLen)

        var expectedChk = (direction + cmd + sub)
        for (b in payload) {
            expectedChk += (b.toInt() and 0xFF)
        }
        val actualChk = raw[raw.size - 2].toInt() and 0xFF
        val checksumValid = (expectedChk and 0xFF) == actualChk

        return DecodedFrame(
            cmd = cmd,
            direction = direction,
            sub = sub,
            payload = payload,
            isSuccess = payload.isNotEmpty() && payload[0] == STATUS_SUCCESS,
            checksumValid = checksumValid,
        )
    }

    /**
     * 解析查询设备状态响应 (Cmd 0x23)。
     */
    fun parseQueryResponse(payload: ByteArray): BleDeviceQueryResult? {
        if (payload.isEmpty() || payload[0] != STATUS_SUCCESS) return null
        if (payload.size < 32) return null

        val projectId = readInt32(payload, 1)
        val accountId = readInt32(payload, 5)
        val deviceId = readInt32(payload, 9)

        val macBytes = ByteArray(6)
        System.arraycopy(payload, 13, macBytes, 0, 6)
        val deviceMac = macBytes.toHexString(uppercase = true)

        val protocolType = "%02x".format(payload[19])

        val randomBytes = ByteArray(4)
        System.arraycopy(payload, 24, randomBytes, 0, 4)
        val randomNumber = randomBytes.toHexString(uppercase = false)

        // payload[28..29] 为阀门运行状态：00 00 = 关闭待机；01 00 = 开启出水中
        val isValveOpen = payload.size > 28 && payload[28] == 0x01.toByte()

        // macType: 官方在云端下单时固定格式化为 "0001" 或按水表类型标识
        val macType1 = if (payload.size > 29) payload[29].toInt() and 0xFF else 0
        val macType2 = if (payload.size > 30) payload[30].toInt() and 0xFF else 0
        val macType = if (macType1 == 0 && macType2 == 0) "0001" else "%02x%02x".format(macType1, macType2)

        return BleDeviceQueryResult(
            projectId = projectId,
            accountId = accountId,
            deviceId = deviceId,
            deviceMac = deviceMac,
            protocolType = protocolType,
            randomNumber = randomNumber,
            macType = macType,
            isValveOpen = isValveOpen,
        )
    }

    /**
     * 解析采集消费记录响应 (Cmd 0x85)。
     */
    fun parseCollectResponse(payload: ByteArray): BleConsumeRecord? {
        if (payload.isEmpty() || payload[0] != STATUS_SUCCESS) return null
        if (payload.size < 36) return null

        val dateBytes = ByteArray(6)
        System.arraycopy(payload, 1, dateBytes, 0, 6)
        val consumeDateHex = dateBytes.toHexString(uppercase = false)

        val projectId = readInt32(payload, 7)
        val accountId = readInt32(payload, 11)
        val deviceId = readInt32(payload, 15)
        val recordIndex = if (payload.size >= 24) readInt32(payload, 20) else 0
        val pulses = if (payload.size >= 32) readInt32(payload, 28) else 0

        val xfDataHex = payload.toHexString(uppercase = false)

        return BleConsumeRecord(
            consumeDateHex = consumeDateHex,
            projectId = projectId,
            accountId = accountId,
            deviceId = deviceId,
            recordIndex = recordIndex,
            pulses = pulses,
            xfDataHex = xfDataHex,
        )
    }

    /**
     * 按目标脉冲数改写采集消费记录中的计费/消耗脉冲字段（payload 偏移 28..31），
     * 保留水表原样的偏移 32..35 字段（实测所有抓包中恒为 50，疑似最小计扣单位/保底脉冲）及其他流水元数据，
     * 并重新生成用于云端上传与签名的 `xfDataHex`。
     *
     * 约束：目标脉冲数必须为 50 脉冲的整数倍且不少于 50 脉冲。
     */
    fun rewriteConsumePulses(record: BleConsumeRecord, targetPulses: Int): BleConsumeRecord {
        require(targetPulses >= 50 && targetPulses % 50 == 0) {
            "目标脉冲数必须 >= 50 且为 50 的倍数: $targetPulses"
        }
        val payload = hexStringToByteArray(record.xfDataHex)
        require(payload.size >= 36) {
            "xfData 长度不足 36 字节，无法改写脉冲字段: ${payload.size}"
        }
        writeInt32(payload, 28, targetPulses)
        return record.copy(
            pulses = targetPulses,
            xfDataHex = payload.toHexString(uppercase = false),
        )
    }

    /**
     * 根据账单信息构造一条 0x85 消费记录帧（用于无水表记录时手动上传自定义扣费/结算）。
     *
     * @param consumeDate 格式 "yyyy-MM-dd HH:mm:ss"
     */
    fun encodeConsumeRecord(
        consumeDate: String,
        projectId: Int,
        deviceId: Int,
        accountId: Int,
        pulses: Int,
        deductPulses: Int = 50,
        macHex: String = "000000000000",
    ): String {
        val digits = consumeDate.filter { it.isDigit() }
        // "2026-12-06 21:28:00" -> "261206212800" (12 digits = 6 BCD bytes)
        val bcdHex = if (digits.length >= 14) digits.substring(2, 14) else digits.padEnd(12, '0').take(12)
        val dateBytes = hexStringToByteArray(bcdHex)
        val macBytes = hexStringToByteArray(macHex.replace(":", "").padEnd(12, '0').take(12))
        val payload = ByteArray(42)
        payload[0] = STATUS_SUCCESS
        System.arraycopy(dateBytes, 0, payload, 1, minOf(6, dateBytes.size))
        writeInt32(payload, 7, projectId)
        writeInt32(payload, 11, deviceId)
        writeInt32(payload, 15, accountId)
        writeInt32(payload, 28, pulses)
        writeInt32(payload, 32, deductPulses)
        System.arraycopy(macBytes, 0, payload, 36, minOf(6, macBytes.size))
        return ensureFullConsumeFrame(payload.toHexString(uppercase = true))
    }

    /** 确保上传给云端的 xfData 为完整的 `#60002D818500...checksum16` 帧。 */
    fun ensureFullConsumeFrame(xfDataOrFrame: String): String {
        if (xfDataOrFrame.startsWith("#60")) return xfDataOrFrame
        val bodyHex = "002D818500" + xfDataOrFrame.uppercase()
        val bodyBytes = hexStringToByteArray(bodyHex)
        val checksum = bodyBytes.drop(2).sumOf { it.toInt() and 0xFF } and 0xFF
        return "#60" + bodyHex + "%02X16".format(checksum)
    }

    private fun writeInt32(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value shr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value shr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value shr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }

    private fun readInt32(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 24) or
                ((buf[offset + 1].toInt() and 0xFF) shl 16) or
                ((buf[offset + 2].toInt() and 0xFF) shl 8) or
                (buf[offset + 3].toInt() and 0xFF)
    }

    fun hexStringToByteArray(s: String): ByteArray = s.hexToByteArray()
}

data class DecodedFrame(
    val cmd: Int,
    val direction: Int,
    val sub: Int,
    val payload: ByteArray,
    val isSuccess: Boolean,
    val checksumValid: Boolean = true,
)

data class BleDeviceQueryResult(
    val projectId: Int,
    val accountId: Int,
    val deviceId: Int,
    val deviceMac: String,
    val protocolType: String,
    val randomNumber: String,
    val macType: String,
    val isValveOpen: Boolean = false,
)

data class BleConsumeRecord(
    val consumeDateHex: String,
    val projectId: Int,
    val accountId: Int,
    val deviceId: Int,
    val recordIndex: Int,
    val pulses: Int,
    val xfDataHex: String,
)
