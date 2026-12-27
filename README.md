# Ophelia

Ophelia 是本地优先的 Android AI 知识库。先导入文档，直接搜原文。需要总结、追问或比较时，再选择本地模型或云端接口。

## 功能

- **文档管理**支持 PDF、EPUB、DOCX、PPTX、XLSX、CSV、TXT、Markdown 和图片。可预览目录、标注版本、按页复核 OCR。
- **搜原文**结合本机全文索引与 BGE 向量检索。来源卡区分检索、送入模型和正文引用，支持查看原文、固定与排除片段。
- **同义词**支持本库自定义别名。输入“电脑”也能找到“计算机”，来源卡保留原文并提示匹配词。
- **检索加速**在本机后台建立紧凑的向量索引，保留原始向量核对分数。可按库查看、关闭和清理加速数据。
- **项目笔记**可收藏问答与引文、导出 Markdown。关联检查提供冲突线索。
- **对话**：本地 GGUF（Qwen / GLM / DeepSeek / Gemma）或任意 OpenAI 兼容云端接口，流式输出
- **模板自适应**：读取 GGUF 自带 `chat_template`（Qwen / GLM / Gemma / Llama3），并清洗残留控制标记
- **工作任务**支持跨库比较、按文档选择范围和独立助理。默认严格资料，另有资料优先、自由回答和只搜原文。
- **识图**：本地 Qwen2-VL-2B 或云端视觉模型
- **语音**：GPT-SoVITS 音色包朗读（可跳过动作描写）、情境声
- **普通聊天**支持自动摘要和长记忆。工作任务按资料范围隔离上下文，不启用自动摘要。
- **生成参数**：温度 / 长度 / TopK / 重复惩罚，支持会话级覆盖与 SillyTavern 预设导入
- **世界书**：常驻 / 关键词 / 向量三种触发，支持 SillyTavern World Info JSON 导入
- **外观**：三套配色 × 明暗、跟随系统、每会话聊天背景、角色卡

## v0.5.2 升级与数据管理

从 [GitHub Releases](https://github.com/B4479/Ophelia/releases/tag/v0.5.2) 下载 [ARM64 手机版](https://github.com/B4479/Ophelia/releases/download/v0.5.2/Ophelia-v0.5.2-arm64-v8a.apk) 或 [x86_64 版](https://github.com/B4479/Ophelia/releases/download/v0.5.2/Ophelia-v0.5.2-x86_64.apk)。官方 ARM64 v0.3.3、v0.3.4、v0.5.0 和 v0.5.1 沿用同一签名，可直接覆盖安装。早期签名可能不兼容，卸载会删除私有数据。建议升级前先导出加密备份。

在知识库的「文档管理」中打开「同义词」，每行填写一组别名，例如 `星舟计划=星舟项目`。自定义词组仅在本库生效，关闭内置词表后仍可使用。引号内的词和带数字的编号不会触发同义词扩展。

已有的有效 BGE 向量无需再次计算。「检索加速」可查看本库的补建进度和存储占用，空间不足时仍可使用原始向量。「仅关键词」的资料可补建语义索引。曾丢失连续标题的文本请从原件重建。旧版消息默认保留在本机。新版备份请使用 v0.5.2 或兼容版本恢复。

全局「本地离线模式」会阻止云端请求和模型下载。项目或任务勾选「仅限本机」可限制其处理方式。使用云端服务可能向所选接口发送问题、历史、资料片段、附件或图片。恢复备份会替换本机数据、清除 API 密钥并开启离线模式。详见[版本说明](release/NOTES-v0.5.2.md)和[验收记录](docs/KNOWLEDGE-v0.5.2.md)。

## 构建

需要 JDK 17、Python 3.11+、Android SDK 35、Build Tools 35.0.0、NDK 26.3.11579264、CMake 3.22.1。Gradle 8.7 由 Wrapper 获取并校验。

```bash
git clone https://github.com/B4479/Ophelia
cd Ophelia
python tools/fetch_native.py
# 配置 ANDROID_HOME 或 local.properties 中的 sdk.dir
./gradlew :app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleRelease
python -m unittest discover -s tests -v
python tools/verify_apk.py app/build/outputs/apk/release/app-arm64-v8a-release-unsigned.apk arm64-v8a
python tools/verify_apk.py app/build/outputs/apk/release/app-x86_64-release-unsigned.apk x86_64
```

Windows 使用 `gradlew.bat`。原生依赖固定在 `native-dependency.properties` 指定提交，不能直接使用最新 llama.cpp。正式签名可用本机 `keystore.properties`，其文件与私钥均不入库。参见 [发布说明](CHANGELOG.md) 和 [发布维护](docs/RELEASING.md)。

## 模型与音色

- 对话 / 识图模型：应用内「模型选择」下载（GGUF），或推入 `files/models/`
- 音色包：设置 → 音色 → 导入 zip；制作方法与格式见 [docs/VOICE_PACK_FORMAT.md](docs/VOICE_PACK_FORMAT.md)，工具在 `tools/`

## 限制

- Android 10 及以上版本，支持 arm64-v8a 和 x86_64
- 本地模型性能取决于手机内存、CPU 和所用模型，本版未重新测量性能
- 本版本尚未完成实体设备端到端验收，已执行的检查见版本说明
- 仓库包含内置 BGE 向量模型和 TTS 词表；对话/视觉模型、音色包、用户角色素材与 API Key 另行配置

## 兼容格式

兼容 SillyTavern（酒馆）的世界书 `World Info` JSON、角色卡内嵌 `character_book` 与生成预设 JSON——仅做格式互通，不含其代码。

## 许可与致谢

代码 MIT（[LICENSE](LICENSE)）；第三方组件与上游项目见 [THIRD_PARTY.md](THIRD_PARTY.md)。

## 交流反馈

QQ：3685683097
