# Plume-语笔 说话人分离（Speaker Diarization）架构与使用指南

> 对应路线图：**Wave 4 · P3-1**（长会议多说话人标注，纯端侧离线运行）

---

## 1. `sherpa-onnx-2.0.3.aar` 可用性核验结论

经 `javap` 静态检查 `android-app/app/libs/sherpa-onnx-2.0.3.aar` 内的 `classes.jar`，已确认当前版本 **原生完整内置 14 个说话人分离与声纹类**，无需额外升级 AAR 或重新编译 JNI：

- `com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization`（含 `process`、`processWithCallback`、`setConfig`、`sampleRate`、`release`）
- `com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig`
- `com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig`
- `com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig`
- `com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig`
- `com.k2fsa.sherpa.onnx.FastClusteringConfig`
- `com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationSegment`（`start`, `end`, `speaker`, `confidence`）

> **关键红线（见 `android-app/docs/PITFALLS.md` #1）**：
> 构造 `OfflineSpeakerDiarization(null, cfg)` 时，第一个参数 `AssetManager` **必须传 `null`**；所有模型均位于外部存储绝对路径，传非 `null` 会走 `AAsset` 分支并在原生层触发静默崩溃退出。

---

## 2. 端侧模型清单与目录结构

说话人分离由两个轻量级 ONNX 模型串联完成（总磁盘占用约 **45 MB**，总运行内存约 **260 MB**）：

| 组件 | 模型文件 / 目录 | 体积 | 作用 |
| :--- | :--- | :--- | :--- |
| 分段（Segmentation） | `sherpa-onnx-pyannote-segmentation-3-0/model.onnx`（兼容 `model.int8.onnx`） | ~6 MB | 检测每一时刻活跃说话人边界 |
| 声纹（Embedding） | `3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx` | ~39 MB | 提取说话人向量用于快速聚类（FastClustering） |

放置路径（优先读取 `diarization/` 子目录，也兼容直接置于 `models/` 根目录）：

```text
<ExternalFilesDir>/models/diarization/
├── sherpa-onnx-pyannote-segmentation-3-0/
│   └── model.onnx
└── 3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx
```

多源下载地址已内置于 `DiarizationModels.segmentationCandidates()` 与 `DiarizationModels.embeddingCandidates()`（顺序：自定义镜像 → GitHub 直连 → gh-proxy 国内加速 → ModelScope）。

---

## 3. 移动端内存预算与安全护栏

| 当前 ASR 模型 | ASR 估算内存 | + 说话人分离（~260 MB） | 8 GB 机型建议 | 12 GB+ 机型建议 |
| :--- | :---: | :---: | :--- | :--- |
| Zipformer 流式 | ~350 MB | **~610 MB** | 流畅推荐 | 流畅推荐 |
| Canary 180M | ~480 MB | **~740 MB** | 流畅推荐 | 流畅推荐 |
| Qwen3-ASR 0.6B / Whisper Turbo | ~1.7 GB | **~1.96 GB** | 可用 | 流畅推荐 |
| Cohere Transcribe 2B | ~3.5 GB | **~3.76 GB** | **不建议同时开启**（UI 弹出内存预警） | 可用 |

- 开关关闭时，录音/文件音频缓冲 **零内存开销**；开启后单次会话最多缓冲 10 分钟 16 kHz 单声道音频（上限约 38 MB）。
- 当估算总占用超过设备总内存 65% 或 8 GB 机型搭配 `cohere-2b` 时，`DiarizationModels.ramWarning()` 会在工作台面板直接给出中文预警。

---

## 4. 代码架构与数据流

```text
Mic / File / System Audio (16 kHz mono Float32)
   ├──> Pipeline (VAD + ASR) ──> ChatAdapter (FinalLine 列表)
   └──> 有界录音缓冲（仅开关打开时记录）
            │  会话结束 / 文件转写完成
            ▼
       DiarizerEngine.diarize(pcm)  [OfflineSpeakerDiarization(null, cfg)]
            │  返回 List<DiarizationSegment>
            ▼
       SpeakerAssigner.assign(lines, segments)
            │  按最大时间重叠对齐（无重叠回退 <= 0.5s 最近段）
            │  按首次出现顺序规范编号为 S1 / S2 / S3…
            ▼
       ChatAdapter.applySpeakerLabels()  +  SrtExport（输出 `[S1] 原文`）
```

### 涉及核心文件
- Android 纯逻辑：`android-app/app/src/main/java/com/yg/frenchasr/core/SpeakerDiarization.kt`
- Android 原生引擎：`android-app/app/src/main/java/com/yg/frenchasr/asr/DiarizerEngine.kt`
- Android 导出与 UI：`SrtExport.kt`、`AsrSettings.kt`、`ChatAdapter.kt`、`MainActivity.kt`、`drawer_params.xml`
- Android 单元测试：`android-app/app/src/test/java/com/yg/frenchasr/core/SpeakerDiarizationTest.kt`
- iOS 对齐实现：`ios-app/Sources/PlumeCore/PlumeModels.swift`（`DiarizationSegment` + `SpeakerAssigner`）与 `ios-app/Sources/PlumeEngine/SherpaBridge.swift`
