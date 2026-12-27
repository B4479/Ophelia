# 发布维护

自 v0.3.3 起沿用同一发布证书。对比上次正式 APK，核对签名证书 SHA-256 为 `b05c2c1dc4571e485af477b67b4bdc7a0e687337f1a02adc28e2f2d12efda0d4`。签名不同会导致无法覆盖安装。

## 常规本地发布

1. 使用 JDK 17、Python 3.11+ 和 README 中指定的 SDK/NDK/CMake。
2. 执行 tools/fetch_native.py；不要使用任意最新 llama.cpp。
3. 运行 README 的单元测试、Debug 与 Release Lint、双架构构建、Python 测试和原生流式文本边界检查。
4. 用已备份的同一发布私钥分别签名，执行 apksigner verify、zipalign -c -P 16 4 和 tools/verify_apk.py。校验脚本的第二个参数填写 arm64-v8a 或 x86_64，以检查 ELF 架构、五个本机库、必需的 PDF 与 ONNX 类和 EST 模块移除情况。
5. 在草稿中上传两份签名 APK 和包含两行摘要的 SHA256SUMS，以及 SIGNATURE.txt、NATIVE-ALIGNMENT.json、SOURCE-COMMIT.txt 和 RELEASE-NOTES.md。
6. 运行 apk-upgrade.yml 并填写候选标签。核对工作流对应的提交号，等待 Android 10 新装和 Android 11、15 从 v0.5.1 覆盖升级全部通过。标签留空仅检查旧版导入。
7. 确认候选构建和安装检查成功后公开发布。复核标签指向、公开下载内容和证书。下一版发布前将基准包更新为上个正式版本。

keystore.properties 和所有私钥都必须留在仓库外或被忽略，密码不要传入日志或明文工作流。
Android 10+ 的 APK 可使用 v2/v3 签名，无需 v1。

## 候选构建

手动触发 release-candidate 仅构建未签名 APK，不再生成临时发布密钥。v0.3.3 的签名轮换已经完成，历史记录可在对应 Git 标签中查阅。后续正式版在维护者本机使用原密钥签名并核对证书。上传后将 GitHub 资产的 SHA-256 与本地文件逐一比对。

## 验证边界

自动测试涵盖数据库迁移、引用和附件清理、分支上下文、导入检查点、模型路由、常用文档解析、世界书、数字朗读和 Python 文件安全。原生辅助测试检查 UTF-8 和停止词边界。它们不能替代真实模型和设备上的推理、OCR、播放及压力测试。
