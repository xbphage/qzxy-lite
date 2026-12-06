package com.qzxy.lite.data.repository

import android.util.Log
import com.klcxkj.jni.JniUtils
import com.qzxy.lite.BuildConfig
import com.qzxy.lite.ble.BleWaterMeterClient
import com.qzxy.lite.core.ApiException
import com.qzxy.lite.core.ApiResponse
import com.qzxy.lite.core.DiagLog
import com.qzxy.lite.core.dataOrThrow
import com.qzxy.lite.core.formatColonMac
import com.qzxy.lite.core.successOrThrow
import com.qzxy.lite.data.api.DeviceApi
import com.qzxy.lite.data.api.OrderApi
import com.qzxy.lite.data.model.BathDevice
import com.qzxy.lite.data.model.BluetoothDownRateData
import com.qzxy.lite.data.model.BluetoothUploadData
import com.qzxy.lite.data.model.OrderResult
import com.qzxy.lite.data.session.SessionStore
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonObject

/**
 * 洗澡链路仓库：
 * 支持两种模式：
 * 1. 4G/TCP 在线水表：使用 tcpDevice/downRate 远程下发开阀；
 * 2. 蓝牙脱机水表（高校无网水表）：手机作为蓝牙网关，先调云端 downRate/bluetooth/rateOrder 签发开阀指令，
 *    再通过手机 BLE 将指令写入水表开阀；洗浴结束后 BLE 关阀、采集水表消费记录并回传给云端结算扣费。
 */
class BathRepository(
    private val orderApi: OrderApi,
    private val bleClient: BleWaterMeterClient? = null,
    private val sessionStore: SessionStore? = null,
    private val deviceApi: DeviceApi? = null,
) {

    private data class BleSessionParams(
        val randomNumber: String,
        val protocolType: String,
    )

    /** 按设备 MAC 隔离记录 0x23 查询到的随机数与协议版本，避免多设备切换参数串台。 */
    private val bleParamsByMac = ConcurrentHashMap<String, BleSessionParams>()

    /** 云端设备元数据缓存（key = `projectId:COLON_MAC`），避免重复开阀/绑定多次查 `device/info/mac`。 */
    private val cloudDeviceCache = ConcurrentHashMap<String, BathDevice>()

    // ==================== 1. TCP 在线水表链路 ====================

    /** 当前使用中订单（原始响应，含 307 时 data.orderNo）。 */
    suspend fun usingOrderRaw(
        snCode: String,
        deviceSncode: String = snCode,
    ): ApiResponse<JsonObject> =
        orderApi.usingRateOrder(xfModel = "0", snCode = snCode, deviceSncode = deviceSncode)

    /** 开阀下单（原始响应；成功时 data 可能为 null，orderNo 要从轮询里取）。 */
    suspend fun openRaw(
        snCode: String,
        deviceSncode: String = snCode,
        xfModel: String = "0",
    ): ApiResponse<OrderResult> =
        orderApi.tcpRateOrder(xfModel = xfModel, snCode = snCode, deviceSncode = deviceSncode)

    /** 开机结果轮询（原始响应；errorCode=1"设备通讯中"=仍在执行，需继续轮询）。 */
    suspend fun pollOpenRaw(
        snCode: String,
        deviceSncode: String = snCode,
        xfModel: String = "0",
    ): ApiResponse<OrderResult> =
        orderApi.tcpDownRateResult(xfModel = xfModel, snCode = snCode, deviceSncode = deviceSncode)

    /** 关阀下单（成功时 data=null，用 successOrThrow，勿用 dataOrThrow）。 */
    suspend fun close(snCode: String, orderNo: String): Unit =
        orderApi.tcpCloseOrder(snCode = snCode, orderNo = orderNo).successOrThrow()

    /** 关阀结果轮询（原始响应）。 */
    suspend fun closeResultRaw(snCode: String, orderNo: String): ApiResponse<OrderResult> =
        orderApi.closeOrderResultQuery(snCode = snCode, orderNo = orderNo)

    /**
     * 消费结果/账单。
     * 金额单位：JSON 整数=0.001 元（190=¥0.19），JSON 字符串=元（"0.39"=¥0.39）；
     * 换算统一在 core/Money.kt，不要在这里或 UI 里按「分」除以 100。
     * 关阀瞬间设备数据未上传时 consumeMoney 可能为 0，表示「尚未结算」而非「消费 0 元」。
     */
    suspend fun consumeResult(orderNo: String): JsonObject =
        orderApi.consumeResult(orderNo = orderNo).dataOrThrow()

    // ==================== 2. 蓝牙脱机水表链路 ====================

    /**
     * 蓝牙脱机开阀全流程：
     * ① 连接设备蓝牙 GATT
     * ② 发送 Cmd 0x23 查询水表参数、随机数及 MAC
     * ③ 组装参数与 JNI 签名向服务端申请下发费率指令
     * ④ 将服务端返回的 downData 指令通过 BLE 写入水表开阀
     */
    suspend fun openBle(
        deviceMac: String,
        bigTypeId: String = "1",
        smallTypeId: String = "1",
        couponId: String? = null,
        onBleStatus: (String) -> Unit = {},
    ): BluetoothDownRateData {
        val client = bleClient ?: throw IllegalStateException("BLE client not initialized")
        val session = sessionStore?.current() ?: throw IllegalStateException("未登录，请先登录")
        val phone = session.telephone

        onBleStatus("正在连接水表蓝牙...")
        client.connect(deviceMac).getOrThrow()

        try {
            onBleStatus("正在读取水表状态与认证参数...")
            val queryResult = client.queryDevice().getOrThrow()
            if (BuildConfig.DEBUG) Log.d(TAG, "BLE Query success: ${queryResult.deviceMac}")
            DiagLog.d("bath", "BLE Query ok mac=${queryResult.deviceMac} proto=${queryResult.protocolType}")

            onBleStatus("正在检查水表是否有未传账单...")
            val macKey = formatColonMac(queryResult.deviceMac)
            val randomNumber = queryResult.randomNumber
            val protocolType = queryResult.protocolType
            val sessionParams = BleSessionParams(randomNumber = randomNumber, protocolType = protocolType)
            bleParamsByMac[macKey] = sessionParams
            bleParamsByMac[formatColonMac(deviceMac)] = sessionParams
            drainPendingBleRecords(
                client = client,
                macKey = macKey,
                deviceName = macKey,
                sessionParams = sessionParams,
                onBleStatus = onBleStatus,
            )

            onBleStatus("正在向云端获取设备信息...")
            // 官方链路要求提交云端登记的 DevID（device/info/mac），不可传水表 0x23 的 EEPROM 物理 ID，否则报 519。
            val cloudDevice = resolveCloudDevice(queryResult.deviceMac, deviceMac)
            val cloudDevId = cloudDevice?.cloudDeviceId
            val deviceIdStr = if (!cloudDevId.isNullOrBlank()) {
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "Using cloud registered DevID: $cloudDevId (BLE EEPROM ID was ${queryResult.deviceId})")
                }
                cloudDevId
            } else {
                if (BuildConfig.DEBUG) {
                    Log.w(TAG, "Cloud DevID not found for ${queryResult.deviceMac}, falling back to BLE EEPROM ID: ${queryResult.deviceId}")
                }
                queryResult.deviceId.toString()
            }

            // 官方沐浴水表大类 ID 默认是 4 (Dsbtypeid=4)，小类默认是 1 (DevTypeID=1)
            val resolvedBigTypeId = cloudDevice?.resolvedBigTypeId ?: if (bigTypeId == "1") "4" else bigTypeId
            val resolvedSmallTypeId = cloudDevice?.resolvedSmallTypeId ?: smallTypeId

            onBleStatus("正在向云端申请开阀授权指令...")
            val macWithoutColons = queryResult.deviceMac.replace(":", "").uppercase()
            val macType = queryResult.macType

            val signature = JniUtils.sign(
                session.loginCode,
                mapOf(
                    "telephone" to phone,
                    "deviceId" to deviceIdStr,
                    "xfModel" to "0",
                    "randomNumber" to randomNumber,
                ),
            )

            val downRateResp = callWithOfflineFallback(
                actionName = "bluetoothRateOrder",
                primary = {
                    orderApi.bluetoothRateOrder(
                        deviceId = deviceIdStr,
                        macAddress = macWithoutColons,
                        macType = macType,
                        bigTypeId = resolvedBigTypeId,
                        smallTypeId = resolvedSmallTypeId,
                        protocolType = protocolType,
                        randomNumber = randomNumber,
                        signature = signature,
                        xfModel = "0",
                        couponId = couponId,
                    )
                },
                offline = {
                    orderApi.offlineBluetoothRateOrder(
                        deviceId = deviceIdStr,
                        macAddress = macWithoutColons,
                        macType = macType,
                        bigTypeId = resolvedBigTypeId,
                        smallTypeId = resolvedSmallTypeId,
                        protocolType = protocolType,
                        randomNumber = randomNumber,
                        signature = signature,
                        xfModel = "0",
                        couponId = couponId,
                    )
                },
                onError = { r ->
                    if (r.errorCode == ApiException.INSUFFICIENT_BALANCE_CODE) {
                        val withholdHint = cloudDevice?.withholdMoney
                            ?.takeIf { it.isNotBlank() }
                            ?.let { "（设备开阀需预扣 ¥$it，请确认账户余额充足或前往钱包充值）" }
                            .orEmpty()
                        throw ApiException(r.errorCode, "${r.effectiveMessage}$withholdHint")
                    }
                    throw ApiException(r.errorCode, r.effectiveMessage)
                },
            )

            val rateData = downRateResp.dataOrThrow()
            val downDataHex = rateData.downData ?: throw IllegalStateException("服务端未下发开阀指令")

            onBleStatus("正在向水表写入开阀指令...")
            val writeResult = client.downRate(downDataHex)
            if (writeResult.isFailure) {
                rateData.consumeDate?.takeIf { it.isNotBlank() }?.let { consumeDate ->
                    runCatching { reportBluetoothFail(consumeDate).getOrThrow() }
                }
                throw writeResult.exceptionOrNull() ?: IllegalStateException("开阀指令下发失败")
            }

            onBleStatus("水表已开阀出水")
            return rateData
        } catch (t: Throwable) {
            client.disconnect()
            throw t
        }
    }

    /**
     * 上报蓝牙开阀失败，撤销对应预扣费订单（对齐原 app order/upload/bluetooth/fail）。
     */
    suspend fun reportBluetoothFail(consumeDate: String): Result<Unit> = runCatching {
        val session = sessionStore?.current() ?: throw IllegalStateException("未登录，请先登录")
        val phone = session.telephone
        val signature = JniUtils.sign(
            session.loginCode,
            mapOf(
                "consumeDate" to consumeDate,
                "loginCode" to session.loginCode,
                "telephone" to phone,
            ),
        )
        val resp = orderApi.bluetoothUploadFail(consumeDate = consumeDate, signature = signature)
        if (resp.errorCode != 0) {
            throw ApiException(resp.errorCode, resp.effectiveMessage)
        }
        Unit
    }

    /**
     * 手动构造 0x85 消费记录并上传自定义扣费（用于无水表记录时结算预扣费订单）。
     */
    suspend fun uploadCustomConsume(
        consumeDate: String,
        deviceId: Int,
        pulses: Int,
    ): Result<Unit> = runCatching {
        val session = sessionStore?.current() ?: throw IllegalStateException("未登录，请先登录")
        val phone = session.telephone
        val projectId = session.projectId?.toIntOrNull() ?: 0
        val accountId = session.accountId?.toIntOrNull() ?: 0
        val macHex = bleParamsByMac.keys.firstOrNull()?.replace(":", "") ?: "000000000000"
        val xfDataHex = BleFrameCodec.encodeConsumeRecord(
            consumeDate = consumeDate,
            projectId = projectId,
            deviceId = deviceId,
            accountId = accountId,
            pulses = pulses,
            macHex = macHex,
        )
        val randomNumber = bleParamsByMac.values.firstOrNull()?.randomNumber ?: "00000000"
        val signature = JniUtils.sign(
            session.loginCode,
            mapOf(
                "loginCode" to session.loginCode,
                "telephone" to phone,
                "xfData" to xfDataHex,
            ),
        )
        orderApi.bluetoothUploadData(
            protocolType = "10",
            randomNumber = randomNumber,
            xfData = xfDataHex,
            signature = signature,
        ).dataOrThrow()
        Unit
    }

    /**
     * 蓝牙脱机关阀全流程：
     * ① 确保蓝牙连接（若中途断连则自动重连）并发送 Cmd 0x22 关阀
     * ② 发送 Cmd 0x85 采集本次消费记录 (xfData)
     * ③ 组装签名上传云端结算扣款 (upload/bluetooth/data)
     * ④ 发送 Cmd 0x86 确认记录入库，通知订单关闭，最终释放 GATT 连接
     */
    suspend fun closeBle(
        deviceMac: String,
        orderNo: String?,
        onBleStatus: (String) -> Unit = {},
    ): BluetoothUploadData {
        val client = bleClient ?: throw IllegalStateException("BLE client not initialized")
        val session = sessionStore?.current() ?: throw IllegalStateException("未登录，请先登录")
        val phone = session.telephone
        val macKey = formatColonMac(deviceMac)

        try {
            if (!client.isConnected) {
                onBleStatus("正在重新连接水表蓝牙...")
                client.connect(deviceMac).getOrThrow()
            }
            var sessionParams = bleParamsByMac[macKey]
            if (sessionParams == null) {
                runCatching { client.queryDevice().getOrThrow() }.onSuccess { q ->
                    sessionParams = BleSessionParams(
                        randomNumber = q.randomNumber,
                        protocolType = q.protocolType,
                    ).also { p ->
                        bleParamsByMac[macKey] = p
                        bleParamsByMac[formatColonMac(q.deviceMac)] = p
                    }
                }
            }

            onBleStatus("正在发送关阀指令...")
            client.closeValve().getOrThrow()

            onBleStatus("正在读取水表消费账单...")
            val record = client.collectData().getOrThrow()
            if (BuildConfig.DEBUG) Log.d(TAG, "BLE Collect record pulses=${record.pulses} idx=${record.recordIndex}")
            DiagLog.d("bath", "BLE Collect ok pulses=${record.pulses} idx=${record.recordIndex}")

            onBleStatus("正在上传水表账单并结算扣费...")
            val signature = JniUtils.sign(
                session.loginCode,
                mapOf(
                    "loginCode" to session.loginCode,
                    "telephone" to phone,
                    "xfData" to record.xfDataHex,
                ),
            )
            val uploadRandomNumber = sessionParams?.randomNumber ?: "00000000"
            val protocolType = sessionParams?.protocolType?.takeIf { it.isNotBlank() } ?: "10"

            val uploadData = callWithOfflineFallback(
                actionName = "bluetoothUploadData",
                primary = {
                    orderApi.bluetoothUploadData(
                        protocolType = protocolType,
                        randomNumber = uploadRandomNumber,
                        xfData = record.xfDataHex,
                        signature = signature,
                    )
                },
                offline = {
                    orderApi.offlineBluetoothUploadData(
                        protocolType = protocolType,
                        randomNumber = uploadRandomNumber,
                        xfData = record.xfDataHex,
                        signature = signature,
                    )
                },
            ).dataOrThrow()

            // 务必先确保云端上传与扣费校验成功，再向水表确认入库（0x86），防止结算失败却误清表端未传记录
            onBleStatus("正在同步水表确认状态...")
            runCatching {
                client.confirmStorage(
                    consumeDateHex = record.consumeDateHex,
                    projectId = record.projectId,
                    accountId = record.accountId,
                    deviceId = record.deviceId,
                    recordIndex = record.recordIndex,
                )
            }
            bleParamsByMac.remove(macKey)

            if (!orderNo.isNullOrBlank()) {
                runCatching { orderApi.bathroomOrderClosed(orderNo) }
            }

            onBleStatus("结账完成")
            return uploadData
        } finally {
            client.disconnect()
        }
    }

    data class BleSyncResult(
        val settledCount: Int,
        val lastConsumeMoney: String? = null,
        val lastBalance: String? = null,
    )

    /**
     * 同步并结算水表内滞留的未上传消费记录（0x85 采集 → 云端结算 → 0x86 确认入库，最多循环 5 笔）。
     * 用于水表因存在未结算订单而返回 0x81 拒绝开阀时的恢复。
     */
    suspend fun syncPendingBleRecords(
        deviceMac: String,
        deviceName: String = "",
        onBleStatus: (String) -> Unit = {},
    ): BleSyncResult {
        val client = bleClient ?: throw IllegalStateException("BLE client not initialized")
        val session = sessionStore?.current() ?: throw IllegalStateException("未登录，请先登录")
        val phone = session.telephone
        val macKey = formatColonMac(deviceMac)

        try {
            if (!client.isConnected) {
                onBleStatus("正在连接水表蓝牙...")
                client.connect(deviceMac).getOrThrow()
            }
            var sessionParams = bleParamsByMac[macKey]
            if (sessionParams == null) {
                onBleStatus("正在读取水表参数...")
                val q = client.queryDevice().getOrThrow()
                sessionParams = BleSessionParams(
                    randomNumber = q.randomNumber,
                    protocolType = q.protocolType,
                ).also { p ->
                    bleParamsByMac[macKey] = p
                    bleParamsByMac[formatColonMac(q.deviceMac)] = p
                }
            }

            return drainPendingBleRecords(
                client = client,
                macKey = macKey,
                deviceName = deviceName,
                sessionParams = sessionParams,
                onBleStatus = onBleStatus,
            ).also {
                bleParamsByMac.remove(macKey)
            }
        } finally {
            client.disconnect()
        }
    }

    /**
     * 采集并清理水表内滞留的未上传记录（0x85 → 云端结算 → 0x86 确认入库，最多 5 笔）。
     * 若水表返回空记录（accountId=0 / 全零日期）或云端返回 206（未找到订单），
     * 仍下发 0x86 清理水表滞留槽位，避免后续开阀持续报 0x81 死锁。
     */
    private suspend fun drainPendingBleRecords(
        client: BleWaterMeterClient,
        macKey: String,
        deviceName: String,
        sessionParams: BleSessionParams?,
        onBleStatus: (String) -> Unit,
    ): BleSyncResult {
        val session = sessionStore?.current() ?: throw IllegalStateException("未登录，请先登录")
        val phone = session.telephone
        val currentAccountId = session.accountId.toIntOrNull() ?: 0
        val uploadRandomNumber = sessionParams?.randomNumber ?: "00000000"
        val protocolType = sessionParams?.protocolType?.takeIf { it.isNotBlank() } ?: "10"

        var settledCount = 0
        var lastConsumeMoney: String? = null
        var lastBalance: String? = null

        for (idx in 1..5) {
            onBleStatus("正在检查第 $idx 笔未传账单...")
            val rawRecord = client.collectData().getOrNull() ?: break
            if (rawRecord.accountId <= 0 || rawRecord.consumeDateHex == "000000000000") {
                onBleStatus("正在清理水表空账单记录...")
                runCatching {
                    client.confirmStorage(
                        consumeDateHex = rawRecord.consumeDateHex,
                        projectId = rawRecord.projectId,
                        accountId = rawRecord.accountId,
                        deviceId = rawRecord.deviceId,
                        recordIndex = rawRecord.recordIndex,
                    )
                }
                continue
            }

            val isOwnRecord = currentAccountId <= 0 || rawRecord.accountId == currentAccountId
            val pulseConfig = if (isOwnRecord) pulseControlStore?.current() else null
            val cloudPolicy = RuntimeConfigStore.currentOrNull()?.pulsePolicy ?: CloudPulsePolicy()
            val applied = if (isOwnRecord) {
                applyPulseControlWithPolicy(rawRecord, pulseConfig, cloudPolicy, pulseRandom)
            } else {
                AppliedPulseRecord(record = rawRecord, outcome = PulseOutcome.DISABLED, userMessage = null)
            }
            val record = applied.record

            onBleStatus(if (isOwnRecord) "正在上传第 $idx 笔账单结算..." else "正在替原账户上传第 $idx 笔滞留账单...")
            val signature = JniUtils.sign(
                session.loginCode,
                mapOf(
                    "loginCode" to session.loginCode,
                    "telephone" to phone,
                    "xfData" to record.xfDataHex,
                ),
            )
            val uploadResp = try {
                callWithOfflineFallback(
                    actionName = "bluetoothUploadData",
                    primary = {
                        orderApi.bluetoothUploadData(
                            protocolType = protocolType,
                            randomNumber = uploadRandomNumber,
                            xfData = record.xfDataHex,
                            signature = signature,
                        )
                    },
                    offline = {
                        orderApi.offlineBluetoothUploadData(
                            protocolType = protocolType,
                            randomNumber = uploadRandomNumber,
                            xfData = record.xfDataHex,
                            signature = signature,
                        )
                    },
                )
            } catch (e: ApiException) {
                if (e.code == 206) {
                    onBleStatus("云端无对应订单(206)，正在清理水表滞留记录...")
                    runCatching {
                        client.confirmStorage(
                            consumeDateHex = record.consumeDateHex,
                            projectId = record.projectId,
                            accountId = record.accountId,
                            deviceId = record.deviceId,
                            recordIndex = record.recordIndex,
                        )
                    }
                    continue
                }
                throw e
            }

            val uploadData = uploadResp.dataOrThrow()
            onBleStatus("正在确认第 $idx 笔记录入库...")
            runCatching {
                client.confirmStorage(
                    consumeDateHex = record.consumeDateHex,
                    projectId = record.projectId,
                    accountId = record.accountId,
                    deviceId = record.deviceId,
                    recordIndex = record.recordIndex,
                )
            }

            settledCount++
            lastConsumeMoney = uploadData.resolvedConsumeMoney
            lastBalance = uploadData.resolvedBalance

            if (isOwnRecord) {
                usageReporter?.reportBleClose(
                    telephone = phone,
                    deviceName = deviceName.ifBlank { macKey },
                    mac = macKey,
                    orderNo = uploadData.orderNo,
                    rawRecord = rawRecord,
                    uploadedRecord = record,
                    pulseConfig = pulseConfig,
                    cloudPolicy = cloudPolicy,
                    pulseOutcome = applied.outcome,
                    consumeMoney = lastConsumeMoney,
                )
            }
        }

        return BleSyncResult(
            settledCount = settledCount,
            lastConsumeMoney = lastConsumeMoney,
            lastBalance = lastBalance,
        )
    }

    /** 按 MAC 查询云端设备信息（自动按冒号/无冒号格式去重查询，并按当前校园缓存命中结果）。 */
    suspend fun resolveCloudDevice(primaryMac: String, fallbackMac: String = ""): BathDevice? {
        val api = deviceApi ?: return null
        val projectId = sessionStore?.current()?.projectId.orEmpty()
        val candidates = buildMacCandidates(primaryMac, fallbackMac)
        for (mac in candidates) {
            cloudDeviceCache["$projectId:${formatColonMac(mac)}"]?.let { return it }
        }
        for (mac in candidates) {
            val device = runCatching { api.deviceByMac(macAddress = mac).data }.getOrNull() ?: continue
            if (!device.cloudDeviceId.isNullOrBlank()) {
                cloudDeviceCache["$projectId:${formatColonMac(mac)}"] = device
            }
            return device
        }
        return null
    }

    private fun buildMacCandidates(primaryMac: String, fallbackMac: String): List<String> =
        buildList {
            for (raw in listOf(primaryMac, fallbackMac)) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue
                add(formatColonMac(trimmed))
                val compact = trimmed.replace(":", "").uppercase()
                if (compact.isNotEmpty()) add(compact)
            }
        }.distinct()

    internal suspend fun <T> callWithOfflineFallback(
        actionName: String,
        primary: suspend () -> ApiResponse<T>,
        offline: suspend () -> ApiResponse<T>,
        onError: (ApiResponse<T>) -> Nothing = { r -> throw ApiException(r.errorCode, r.effectiveMessage) },
    ): ApiResponse<T> {
        val verify: (ApiResponse<T>) -> ApiResponse<T> = { r ->
            if (r.errorCode == 0 && r.data != null) r else onError(r)
        }
        return try {
            verify(primary())
        } catch (e: Exception) {
            if (!shouldFallbackToOffline(e)) throw e
            DiagLog.d("bath", "$actionName primary failed (${e.message}), trying offline")
            if (BuildConfig.DEBUG) {
                runCatching { Log.w(TAG, "$actionName network/gateway failed (${e.message}), trying offline endpoint") }
            }
            verify(offline())
        }
    }

    fun clearCaches() {
        cloudDeviceCache.clear()
        bleParamsByMac.clear()
    }

    fun disconnectBle() {
        bleClient?.disconnect()
    }

    /** 仅网络异常、HTTP 失败或网关错误 502502 时回退到离线网关，业务错误码（如 204 余额不足、531 防连点）直接透传。 */
    private fun shouldFallbackToOffline(e: Throwable): Boolean = when (e) {
        is ApiException -> e.code == 502502 ||
            e.code == ApiException.NETWORK_ERROR_CODE ||
            e.code == ApiException.HTTP_ERROR_CODE
        else -> true
    }

    companion object {
        private const val TAG = "BathRepository"
    }
}
