# Ophelia

本地优先的 Android AI 知识库：本地模型模式在手机内处理资料；主动选择云端模型时，会向所选接口发送相关问题、历史、资料片段或图片。回答带来源引用，语音可离线。

## 功能

- **知识库**：PDF / EPUB / DOCX / PPTX / XLSX / TXT / MD / 图片导入，扫描件自动 OCR，后台断点续传
- **检索**：本地 bge-small 向量 + BM25 混合检索，回答里的 `[1]` 可跳到 PDF 原页
- **对话**：本地 GGUF（Qwen / GLM / DeepSeek / Gemma）或任意 OpenAI 兼容云端接口，流式输出
- **模板自适应**：读取 GGUF 自带 `chat_template`（Qwen / GLM / Gemma / Llama3），并清洗残留控制标记
- **工作任务**：引用多个知识库 + 工作助理模板，产出结构化结果
- **识图**：本地 Qwen2-VL-2B 或云端视觉模型
- **语音**：GPT-SoVITS 音色包朗读（可跳过动作描写）、情境声
- **长会话**：自动摘要（保留最近 12 条，更早压缩成记要）+ 长记忆语义召回（Top4）
- **生成参数**：温度 / 长度 / TopK / 重复惩罚，支持会话级覆盖与 SillyTavern 预设导入
- **世界书**：常驻 / 关键词 / 向量三种触发，支持 SillyTavern World Info JSON 导入
- **外观**：三套配色 × 明暗、跟随系统、每会话聊天背景、角色卡

## v0.3.4 升级与数据管理

从 [GitHub Releases](https://github.com/B4479/Ophelia/releases/tag/v0.3.4) 下载 APK。官方 v0.3.3 可直接覆盖安装。更早的签名不兼容，卸载会删除应用私有数据。

在设置中开启「本地离线模式」可阻止应用的云端请求与模型下载。「备份与清理」提供加密导出、恢复预览与残留附件清理。确认恢复会替换本机数据、清除 API 密钥并开启离线模式。备份范围及限制见[版本说明](release/NOTES-v0.3.4.md)。

## 构建

需要 JDK 17、Python 3.11+、Android SDK 35、Build Tools 35.0.0、NDK 26.3.11579264、CMake 3.22.1。Gradle 8.7 由 Wrapper 获取并校验。

```bash
git clone https://github.com/B4479/Ophelia
cd Ophelia
python tools/fetch_native.py
# 配置 ANDROID_HOME 或 local.properties 中的 sdk.dir
./gradlew :app:testDebugUnitTest :app:assembleRelease
python -m unittest discover -s tests -v
python tools/verify_apk.py app/build/outputs/apk/release/app-release-unsigned.apk
```

Windows 使用 `gradlew.bat`。原生依赖固定在 `native-dependency.properties` 指定提交，不能直接使用最新 llama.cpp。正式签名可用本机 `keystore.properties`，其文件与私钥均不入库。参见 [发布说明](CHANGELOG.md) 和 [发布维护](docs/RELEASING.md)。

## 模型与音色

- 对话 / 识图模型：应用内「模型选择」下载（GGUF），或推入 `files/models/`
- 音色包：设置 → 音色 → 导入 zip；制作方法与格式见 [docs/VOICE_PACK_FORMAT.md](docs/VOICE_PACK_FORMAT.md)，工具在 `tools/`

## 限制

- 仅 Android 10+ / arm64-v8a
- 本地模型性能取决于手机内存、CPU 和所用模型，本版未重新测量性能
- 本版本尚未完成实体设备端到端验收，已执行的检查见版本说明
- 仓库包含内置 BGE 向量模型和 TTS 词表；对话/视觉模型、音色包、用户角色素材与 API Key 另行配置

## 兼容格式

兼容 SillyTavern（酒馆）的世界书 `World Info` JSON、角色卡内嵌 `character_book` 与生成预设 JSON——仅做格式互通，不含其代码。

## 许可与致谢

代码 MIT（[LICENSE](LICENSE)）；第三方组件与上游项目见 [THIRD_PARTY.md](THIRD_PARTY.md)。

## 交流反馈

QQ：3685683097
