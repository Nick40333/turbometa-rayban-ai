# TurboMeta sherpa-onnx 多语言唤醒词设计

## 目标

用完全离线的 sherpa-onnx Keyword Spotting（KWS）替换 Picovoice Porcupine。Android 手机在后台持续监听麦克风，用户说出“Lake”、“小乐”或“alaya”中任意一个词时，触发现有快速识图流程。运行时不依赖网络、Picovoice Access Key 或自定义 `.ppn` 文件。

## 范围

本次改造包括：

- 移除 Porcupine 依赖、Access Key 存储和配置界面。
- 引入 sherpa-onnx Android 运行库与中英文 KWS 模型。
- 将现有唤醒前台服务改为单录音流、双 KWS 检测器。
- 保留快速识图的触发、防抖和忙碌状态语义。
- 更新设置页、通知栏和中英文说明。

不包括：语音指令理解、云端 ASR、自训练神经网络、眼镜端固件修改，以及 Meta 原生唤醒词的替换。

## 方案选择

采用“双模型、单录音流”：

- sherpa-onnx 英文 Zipformer KWS 模型识别 `Lake` 和 `alaya`。
- sherpa-onnx 中文 Zipformer KWS 模型识别 `小乐`。
- 一个 `AudioRecord` 实例生成 16 kHz、单声道、PCM 16-bit 音频，同一批样本分发给两个检测器。

不使用单语种模型强行识别另一种语言，因为这会显著降低英文词或中文词的命中率。也不用持续 ASR，因为其功耗、延迟和误触发风险更高。

## 架构

### `SherpaWakeWordEngine`

新的独立组件，负责：

- 从 Android assets 加载中英文 KWS 模型、tokens 和 keywords 配置。
- 为两个模型分别创建 `KeywordSpotter` 和在线流。
- 接收归一化的 `FloatArray` PCM 样本。
- 将两个检测结果归一化为 `LAKE`、`XIAO_LE` 或 `ALAYA`。
- 在检测后立即 reset 对应流。
- 在停止时显式释放原生资源。

该组件不负责 Android Service、通知、快速识图或界面状态。

### `WakeWordService`

用新名称替换 `PorcupineWakeWordService`，保持 Android 前台麦克风服务。它负责：

- 检查 `RECORD_AUDIO` 权限。
- 初始化 16 kHz 单声道 `AudioRecord`。
- 在专用后台线程中每 100 ms 读取音频。
- 将 PCM 16-bit 转换为 `[-1, 1]` 浮点样本并交给引擎。
- 对任意唤醒词采用统一的 10 秒防抖。
- 当快速识图正在处理时忽略新唤醒，收到 `finished` 或 `error` 后恢复。
- 通过现有 `QuickVisionService.ACTION_CAPTURE_AND_ANALYZE` 触发识图。
- 在 `onDestroy` 中停止录音线程，释放 `AudioRecord`、KWS 流和模型。

### UI 与配置

- 设置页保留“唤醒词检测”开关。
- 删除 Picovoice Access Key 入口、存储逻辑和未配置提示。
- 启用说明为“说 Lake、小乐或 alaya 触发快速识图”。
- 前台通知显示当前正在监听的三个词，并保留停止操作。
- 开关状态按用户选择持久化；进程被系统回收后，仅在用户仍启用该功能时重启服务。

## 资源与依赖

- 使用 sherpa-onnx Android AAR/JNI，只打包 TurboMeta 现有 ABI 所需的原生库。
- 使用官方英文 GigaSpeech 3.3M KWS 模型和中文 WenetSpeech 3.3M KWS 模型的 Android 可用导出。
- 模型文件随 APK 发布，首次启用时无需下载。
- 英文 keywords 包含 `LAKE` 和 `ALAYA`；中文 keywords 包含 `小乐`。使用各自模型的 token 编码生成，不共享 tokens 文件。
- 删除 `ai.picovoice:porcupine-android` 依赖。

## 状态流程

1. 用户在设置中启用唤醒词。
2. 前台服务加载模型，创建麦克风和两个 KWS 流。
3. 服务连续读取音频并分发给两个检测器。
4. 任意检测器命中后，服务记录规范化唤醒词并进入忙碌状态。
5. 服务触发快速识图，但保持前台服务存活。
6. 快速识图返回完成或错误广播后，清除忙碌状态。
7. 用户关闭开关或点击通知的停止操作时，释放所有资源。

## 故障处理

- 缺少麦克风权限：不启动录音，设置页显示权限提示。
- 模型或 tokens 缺失：停止服务，记录具体资源错误，不进入无效常驻状态。
- `AudioRecord` 初始化失败或麦克风被占用：停止监听并显示可重试错误。
- 某一语种模型初始化失败：整体启动失败，避免 UI 声称三个词可用但实际仅部分可用。
- 检测线程异常：捕获并释放资源，不在紧密循环中无限重试。
- 快速识图失败：沿用现有错误广播，清除忙碌状态并恢复唤醒监听。

## 性能与功耗

- 仅创建一个 `AudioRecord`，避免重复录音。
- 采用 100 ms 块大小，平衡唤醒延迟与调度开销。
- 使用小型 3.3M KWS 模型，不引入通用 ASR。
- 初始默认为单线程推理，优先降低持续 CPU 占用；只有实机延迟不达标时才调整线程数。
- 不声称达到 Meta 眼镜专用 DSP 的功耗水平。本设计参考其“本地小模型常驻，命中后再启动高成本任务”的分层思路。

## 测试与验收

### 自动化测试

- keywords 配置包含且仅包含三个标准唤醒词。
- 中英文检测结果映射到正确标准值。
- 10 秒防抖内的重复命中不重复触发。
- 快速识图忙碌时不触发新任务，收到完成或错误后恢复。
- 服务停止时释放录音和两个 KWS 流。
- APK 构建检查所有必需模型、tokens、keywords 和 ABI 原生库。

### OPPO Reno8 5G 实机验收

- 应用前台、后台和锁屏后均可分别用三个词唤醒。
- 每个唤醒词在安静环境 0.5–1 米距离测试至少 10 次，记录命中率。
- 电视或对话噪声环境中连续运行至少 30 分钟，记录误触发。
- 连续说同一唤醒词只创建一次快速识图任务。
- 快速识图成功和失败后都能再次唤醒。
- 运行一小时后无服务崩溃、原生内存持续增长或录音线程重复创建。

### 参数调优

首版使用 sherpa-onnx 推荐默认值作为基线，再根据实机录音调整 `keywordsScore`、`keywordsThreshold` 和 `numTrailingBlanks`。中文与英文模型可使用不同阈值。参数调优以降低误触发为优先，不将未验证的单次测试值固化为结论。

## 完成标准

- 项目不再包含 Porcupine 依赖和 Access Key 需求。
- 三个唤醒词任意一个均能在 OPPO 实机触发同一快速识图流程。
- 前台、后台和锁屏场景通过验收。
- 防抖、忙碌状态和失败恢复行为通过自动化测试和实机测试。
- 完整单元测试与 debug APK 构建成功。

