# 趣智校园 Lite 维护手册（MAINTENANCE.md）

本手册记录了 `qzxy-lite` 与官方客户端（当前对齐 `6.5.31`）交互的核心协议细节、常见故障排查与版本更新流程。

---

## 1. 官方协议与签名维护

### 1.1 常见报错与排查
| 报错信息 | 原因 | 处理方式 |
|---|---|---|
| `系统版本错误,请更新到最新版本`（`errorCode: -1`） | 接口路径变更或 `version=` 参数过低 | 检查 `OrderApi.kt` 路径（当前为 `order/bluetooth/app/downRate/rateOrder`、`order/bluetooth/app/upload/data`）及 `ApiConstants.APP_VERSION` |
| `签名错误,请更新版本`（`errorCode: 170`） | 签名盐值 `SIGN_SALT` 轮换，或参与签名的字段集合变化 | 更新 `JniUtils.SIGN_SALT`（`master`）或 `RuntimeConfigStore`（`exp_other`），同步更新 `BleAndCryptoTest.kt` |
| `加密校验失败`（`errorCode: 226`） | `upload/data` 的 `xfData` 未带完整 `#60` 帧头帧尾，或校验和错误 | 确保调用 `BleFrameCodec.ensureFullConsumeFrame(...)`（校验和为 `002D` 之后字节之和 `& 0xFF`） |
| `水表下发费率开阀响应超时` | 对 `downData` 二次套壳，或水表响应慢 | 确认 `BleWaterMeterClient.downRate` 直接下发 `downDataHex` 解码后的字节，`timeoutMs >= 10000L` |

### 1.2 提取新版签名盐值（Frida 通用脚本）
当官方升级导致 `170 签名错误` 时，在已 Root 设备上附加官方 App，在 `JniUtils.signParams1` 调用时扫描 `libklcxkjencry.so` 内存中的 `&key=sign-`：

```javascript
Java.perform(function () {
    var found = false;
    var JniUtils = Java.use("com.klcxkj.jni.JniUtils");
    JniUtils.signParams1.overloads.forEach(function (ov) {
        ov.implementation = function () {
            if (!found) {
                found = true;
                var m = Process.findModuleByName("libklcxkjencry.so");
                if (m) {
                    var pattern = "26 6b 65 79 3d 73 69 67 6e 2d";
                    m.enumerateRanges("r--").forEach(function (range) {
                        try {
                            Memory.scanSync(range.base, range.size, pattern).forEach(function (match) {
                                console.log("[SALT] " + match.address.readUtf8String());
                            });
                        } catch (e) {}
                    });
                }
            }
            return ov.apply(this, arguments);
        };
    });
});
```

---

## 2. 蓝牙水表链路关键约定
1. **开闸前排空（`drainPendingBleRecords`）**：`BathRepository.openBle` 在请求 `rateOrder` 前必须先排空水表残留的 `0x85` 未传记录；若云端返回 `206`（订单已上传），自动发送 `0x86` 确认入库清理表端记录。
2. **下发费率（`downRate`）**：服务端返回的 `downData` 已是完整 `#60...16\n` 帧，直接转为字节发送，禁止再用 `encodeCommand` 二次封装。
3. **上传结算（`upload/data`）**：无论是 `closeBle`、`drainPendingBleRecords` 还是账单页自定义扣费，统一使用 `BleFrameCodec.ensureFullConsumeFrame(...)` 补全 `#60002D818500...checksum16` 完整帧。

---

## 3. 更新与公告（`master` 分支）
- 根目录 `update.json` 控制：
  - `minVersionCode`：低于该版本号时触发不可取消的强制更新弹窗，跳转 `downloadUrl`。
  - `notice`：一次性公告，客户端按 `notice.id` 本地持久化，用户点击「我已知晓」后不再重复弹出。
- CI（`.github/workflows/release.yml`）在推送 `v*` 标签时自动构建签名并发布 `qzxy-lite-${TAG_NAME}.apk` 与固定命名的 `qzxy-lite-latest.apk`。

---

## 4. 常用构建与测试命令
```powershell
# 单元测试（每次修改后必跑）
.\gradlew.bat :app:testDebugUnitTest --no-daemon

# 构建 Release APK
.\gradlew.bat :app:assembleRelease --no-daemon
```
