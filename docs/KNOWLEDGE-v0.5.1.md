# Ophelia v0.5.1 验收方法

## 自动回归

- 运行 `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease` 和 `python -m unittest discover -s tests -v`。原生流式文本边界检查见 CI 的 `native_stream_test.cpp` 步骤。
- 原 60 题为关键词检索专项。新增 `SemanticSearchTest` 核对内置模型摘要和应用分词器输出，默认回放 16 对合成样本的 BGE 向量。模型、分词或样本变化时需要重新生成并复核测试数据。
- `ReliabilityTest` 在 Robolectric 的 Android 10 与 14 环境覆盖关键句截取、同文档问答、数值与否定提示、跨库导出和清理、恢复后补件、索引切换、模型文件复用、消息隔离及分支复制等。测试的 0.5.0 备份由原版本在隔离环境中构造，仅含虚构内容。旧版 0.3.4 样例也继续回归。
- `RegressionTest.simulatedStreamShowsOnlySelectedMaterials` 使用回环地址接收最终请求，检查未授权库标记、离线问题、离线附件正文未出现。没有向外部模型发送任何资料。

## 真实向量模型复核

在独立 Python 3.11 环境安装 numpy 2.2.6 和 onnxruntime 1.22.0，设置 `OPHELIA_ORT_PYTHON` 为该环境解释器的绝对路径。设置 `OPHELIA_SCALE=extended` 可测试 1,000、10,000、50,000 个片段。执行 `./gradlew :app:testDebugUnitTest --tests '*SemanticSearchTest*' --rerun`。输出在 `app/build/reports/knowledge/`。只在审核新模型或测试样本后才用生成的 `semantic-vectors.bin` 更新 `app/src/test/resources/` 中的固定向量。

本版使用项目分词器和仓库内置 ONNX 权重在桌面 CPU 上复核。与恢复向量过滤后的初始实现相比，调整全文索引查询顺序后，同一桌面环境混合检索的中位耗时如下。

| 合成片段数 | 调整前 | 调整后 |
|---|---:|---:|
| 1,000 | 12.5 ms | 7.6 ms |
| 10,000 | 188.9 ms | 74.0 ms |
| 50,000 | 1,567.1 ms | 364.6 ms |

每组一篇文档，重复的 512 维单位向量，关键词无匹配，向量命中，预热三轮后各测九轮。没有计入分词、推理和用户界面。大库仍逐条计算向量相似度。这些数字不可用作手机等待时间或整体问答准确率。短同义词仍可能只列为候选，阈值没有为测试题单独放宽。

## 发布验证

- 用 `tools/verify_apk.py` 和 Android Build Tools 验证原生库 16 KiB 对齐、包名、版本号和签名。比较 v0.5.0 与候选 APK 的证书 SHA-256。
- `apk-upgrade.yml` 供发布人员在签名候选草稿就绪后运行。Android 10 的 x86_64 镜像缺少 ARM64 转译支持，签名覆盖安装选用 Android 11 和 15。在一次性模拟器内安装 v0.5.0，开启飞行模式并禁用 Wi-Fi 与移动数据，创建知识库并导入合成 TXT。输入候选版本标签时继续覆盖安装，在首次搜原文时比对文档中的唯一回执。标签留空只测试旧版建库导入，不能作为升级验收结果。结果以对应提交的 Actions 日志为准。
- 可在 Android 10 及较新系统继续做实机验收。分别关注离线冷启动、扫描件 OCR、生成首字前取消、图文连续问答、语音朗读、下载中断续传、低存储、后台导入恢复、机身温度和峰值内存。自动回归不能替代实机验证。对底层图像编码中的停止操作，仍可能需要等待当前原生调用返回。
