# 提词器实现说明

## 目标与边界

- 前置镜头自拍时，在预览上显示稿子，按说话进度高亮并滚动。
- 识别在本机完成，应用不申请网络权限。
- 提词器不进入成片。成片仍然只是双摄合成画面加麦克风声音。

## 音频链路

`audio/MicrophoneSource` 只创建一个 `AudioRecord`（44.1 kHz、单声道、PCM16），把同一份 PCM 分发给订阅者：

1. `CompositeRecorder` 把 PCM 排队后交给 AAC 编码器。
2. `SherpaAsrEngine` 先经 `LinearResampler` 降到 16 kHz，再送进流式识别。

不另开第二路 `AudioRecord` 的原因：很多机型在已有录音时，第二个客户端只能拿到静音；Android 12 以上还会多一个麦克风指示。分发的代价是识别和录制共享同一采样时钟，这正是成片音画同步需要的。

`LinearResampler` 跨缓冲区保留相位和上一个采样点，避免每 100 ms 一个边界产生咔哒声。

## 识别

- 运行时：sherpa-onnx `v2.0.2`（JitPack）。
- 模型配置：`modelType = "zipformer2"`。这个 checkpoint 来自 zipformer2 配方，写成 `"zipformer"` 会让原生解码器在加载时直接退出（日志只有一行 `attention_dims` 警告，不抛异常）。
- 模型：`sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13`，多口音普通话流式 zipformer，编码器 int8。
- 模型来源：<https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13>
- 许可证：Apache-2.0。模型文件原样放在 `app/src/main/assets/sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13/`，随 APK 分发；再分发时保留该许可证与来源说明。
- 权重约 73 MB（encoder int8 67 MB、decoder 5 MB、joiner 1 MB）。识别线程把部分结果通过回调交给 UI，端点检测后重置流。

### 为什么换掉 14M 模型

2023 年的 14M 中文模型参数量只有十分之一，实测字级错误率 12.9%，常见错误是整词替换（“光合作用”变“光和作用”），提词器因此容易卡住。换成多口音普通话模型后错误率降到 5.9%（同条件基准，5 句教学内容 × 3 音色或语速 × 3 档噪声）。更大的 160 MB 模型只在强噪声下更好（5dB 噪声 6.1% 对 8.7%），体积与 CPU 都不划算，故未采用。

## 匹配与滚动

`teleprompter/PromptTracker` 不依赖 Android，能直接跑 JVM 单测。

1. 稿子按字切分：汉字一字一个 token，拉丁词/数字成组，标点只作分隔。
2. 识别结果同样切分，在游标前后取一个窗口做 LCS 对齐。
3. 分数为 `2 * 匹配数 / (稿子跨度 + 识别词数)`，低于 `0.58` 不前进。
4. 只取最后一个**真正匹配到**的稿子位置作为新游标，所以重复的部分结果不会把游标多推一格。
5. 单次最多前进 16 个 token，避免识别突然跳一段时画面瞬移。
6. 游标只增不减；说错话或识别出无关内容时，画面停在原处，由用户用「上一句/下一句」手动纠正。

## 测试

- JVM：`PromptTrackerTest`、`ScriptTokenizerTest`、`LinearResamplerTest`。
- 设备：`SherpaAsrInstrumentedTest` 把模型自带的 `test_wavs/0.wav` 喂给引擎，断言识别非空，并把结果送进 `PromptTracker` 断言游标前进。

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:connectedDebugAndroidTest
```
