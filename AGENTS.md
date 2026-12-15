# AGENTS.md

本仓库的 AI 协作规范。**任何代码或配置修改前，必须先阅读 [MAINTENANCE.md](MAINTENANCE.md)。**

## 1. 修改与验证流程
1. 修改代码前，先确认当前所在分支（`master` 对应 `zqxy-lite`，`exp_other` / `exp` 对应 `xiaobaphage` 私有仓库，**严禁将实验分支推送到 `xbphage/qzxy-lite`**）。
2. 每次修改 Kotlin / Java / Gradle 代码后，**必须自动运行单元测试验证**：
   ```powershell
   .\gradlew.bat :app:testDebugUnitTest --no-daemon
   ```
   若修改了签名盐值（`SIGN_SALT`）或帧格式，必须同步更新 `BleAndCryptoTest.kt` 并确保全部测试通过。
3. 确认测试通过后，**自动提交到本地 Git**（使用清晰、准确的中文提交信息；除非用户明确要求，否则不要自动 `git push`）。

## 2. 禁止事项
- 不要在 `downRate` 中对服务端返回的 `downData` 二次套壳（`encodeCommand`）。
- 不要向 `order/bluetooth/app/upload/data` 发送缺少 `#60002D818500...checksum16` 帧头帧尾的裸 payload。
- 不要在未确认用户意图的情况下修改 `update.json` 中的 `minVersionCode`。
