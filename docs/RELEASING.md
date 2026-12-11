# 发布维护

v0.3.3 使用新签名。旧签名无法覆盖安装；必须在发布说明中保留迁移限制。

## 常规本地发布

1. 使用 JDK 17、Python 3.11+ 和 README 中指定的 SDK/NDK/CMake。
2. 执行 tools/fetch_native.py；不要使用任意最新 llama.cpp。
3. 运行 gradlew :app:testDebugUnitTest :app:assembleRelease 及 Python tests。
4. 用已备份的同一发布私钥签名，执行 apksigner verify、zipalign -c -P 16 4、tools/verify_apk.py。
5. 发布签名 APK、SHA256SUMS、签名证书指纹和源码提交号，保留发布说明。

keystore.properties 和所有私钥都必须留在仓库外或被忽略，密码不要传入日志或明文工作流。
Android 10+ 的 APK 可使用 v2/v3 签名，无需 v1。

## 本次签名轮换

release-candidate 工作流仅在 release/v0.3.3 分支或手动触发时运行。它生成新 RSA 4096 发布密钥，将密钥和随机密码用 AES-256-GCM 加密，再用仓库中的 RSA 4096 公钥 OAEP-SHA256 封装对称密钥。私钥解密文件留在维护者本机，不入库。

工作流输出签名 APK 和独立的加密恢复包。必须先下载、解密恢复包，并核对恢复密钥的证书 SHA-256 与 APK 签名相同，才能发布对应候选 APK。公开发布不包含恢复包、密码或私钥。

**该生成新密钥的流程仅用于本次轮换。** 后续版本必须使用已经备份的 v0.3.3 发布密钥，否则仍然无法覆盖安装。候选工作流每次运行都会生成不同的密钥，不可把另一次运行的 APK 当成同签名更新。

## 验证边界

自动测试涵盖数据库迁移、引用和附件清理、分支上下文、导入检查点、模型路由、常用文档解析、世界书、数字朗读和 Python 文件安全。原生辅助测试检查 UTF-8 和停止词边界。它们不能替代真实模型和设备上的推理、OCR、播放及压力测试。
