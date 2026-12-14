# Plume-语笔

**把 Android 手机变成一台离线的多语言转写 + 翻译工作台。**

识别、断句、翻译都在手机本地跑。音频不出设备，断网也能用。

![platform](https://img.shields.io/badge/platform-Android%208.0%2B%20arm64-3DDC84?logo=android&logoColor=white)
![kotlin](https://img.shields.io/badge/Kotlin-2.0.21-7F52FF?logo=kotlin&logoColor=white)
![runtime](https://img.shields.io/badge/runtime-sherpa--onnx%202.0.3-1565C0)
![offline](https://img.shields.io/badge/inference-100%25%20on--device-0E9A5C)
![license](https://img.shields.io/badge/license-Apache--2.0-0F1720)

## 这是什么

一个手机 App，把「语音 → 文字 → 译文」整条链路搬到了端侧。

它卖的东西只有两样：**全离线**，和**口袋里的便携**。不需要账号、不需要上传、不需要网络，也不依赖某家厂商的接口。模型自己选、自己下、存在 App 私有目录里，随时能删。

除此之外它就是个普通的转写工具，受限于手机性能，别期待它能替代专业转写服务。

## 功能

| | |
|---|---|
| **输入** | 麦克风实时、音频文件（wav/mp3/m4a…，经 MediaCodec 解码重采样）、系统内录（MediaProjection，抓会议或视频的声音） |
| **识别** | 四种 sherpa-onnx 模型热切换，不重装 App：Cohere 2B / Whisper Turbo / Qwen3-ASR / Canary 180M |
| **多语言** | 按模型能力指定语言或自动检测；模型不支持时明确告知，不假装支持 |
| **切句** | Silero VAD 双轨：草稿实时滚动（只看最近 N 秒，省算力），静音后整段落定稿；阈值、静音时长、最长句长可调 |
| **提示词 / 热词** | 可注入对话提示词；Qwen 支持 per-stream 热词。这是给模型一点上下文，不是术语库，效果有限 |
| **翻译** | 端侧 NLLB-600M、端侧 OPUS-MT；也可切回云端 Gemini / Google / MyMemory |
| **导出** | 定稿可复制、导出 TXT、导出 SRT（带时间轴）、逐句重试翻译 |
| **界面** | 四个页面（转写 / 模型与输入 / 翻译 / 切句与参数）、亮暗双主题、跟随系统 |
| **自动化** | 塞一个 `autotest.flag`，冷启动自动跑内置示例，把 RTF / RSS / 译文写进 logcat |

## 模型

四种，按「内存 / 速度 / 语言覆盖」自己权衡，随时切：

| id | 模型 | 下载 | 解压 | 内存 | 语言 | 热词 |
|---|---|---|---|---|---|---|
| `cohere-2b` ★默认 | Cohere Transcribe 2B INT8 | 1.6 GB | ~2.6 GB | 3.5 GB | 14 语种，需指定，可锁定 | ✗ |
| `whisper-turbo` | Whisper Large-v3-Turbo INT8 | 538 MB | ~1.1 GB | 1.7 GB | 99 语种，可锁定或自动检测 | ✗ |
| `qwen3-asr` | Qwen3-ASR INT8 | 838 MB | ~0.98 GB | 1.7 GB | 自动检测，无语言参数 | ✓ |
| `canary-180m` | NVIDIA Canary 180M Flash INT8 | 147 MB | ~198 MB | 480 MB | fr / en / es / de，构建期固定 | ✗ |

模型不进 APK（会把包撑到 GB 级）。App 内「模型管理」可直接下载（GitHub 直链、Range 续传、可取消、下完自动解压），也可以从电脑 `adb push` 过去，快得多。

权重来源：<https://github.com/k2-fsa/sherpa-onnx/releases>（`asr-models` 标签下的 int8 发布物）。

## 翻译

| id | 引擎 | 出设备 | 说明 |
|---|---|---|---|
| `local-nllb` | NLLB-200 distilled 600M（ONNX int8） | 否 | 1.1 GB，单跳解码，质量更好 |
| `local-opus` | OPUS-MT fr→en→zh 两段级联（ONNX int8 ×2） | 否 | 282 MB，快一倍，专名容易崩 |
| `gemini` | Gemini 2.5 Flash | 是 | 可用上下文句子纠错，需自己的 API Key |
| `google` | Google 免费翻译接口 | 是 | 无需 Key |
| `mymemory` | MyMemory | 是 | 无需 Key，有每日额度 |

端侧两套目前配置的是**法语 → 中文**。NLLB 权重本身覆盖多语对，接更多语对是后面的事，现在没有做（`scripts/export_onnx_mt.py` 是导出脚本，仓库不含权重）。

## 实测

真机 OnePlus PKX110（Snapdragon 8 Elite，8 核，Android 17），4 线程，16 kHz 单声道。

| 模型 | 加载 | RTF | 峰值内存 | 备注 |
|---|---|---|---|---|
| Cohere Transcribe 2B INT8 | ~2.5 s | — | 2.1–3.5 GB | 准确度最高，也最吃内存 |
| Whisper Large-v3-Turbo INT8 | ~2 s | 0.88–1.19 | ~1.7 GB | 约 1× 实时，适合事后跑 |
| **Canary 180M Flash INT8** | **757 ms** | **0.081–0.101** | **463 → 591 MB** | 轻量档，准确度明显低于 Cohere（`entièrement → tirement`、`claire → pierre`） |
| Qwen3-ASR INT8 | ~2 s | — | ~1.7 GB | 唯一支持热词 |

首字延迟 0.7–1.3 s：要等 VAD 判静音，不是流式模型。

端侧翻译（同一台手机）：

| 引擎 | 体积 | 加载 | 单段耗时 | 峰值内存 | 质量 |
|---|---|---|---|---|---|
| **NLLB-200 600M**（ONNX int8，单跳） | 1.1 GB | 5.7 s | 148–435 ms | 2.4 GB | `药物监督会议在克莱蒙特-费兰举行.` |
| OPUS-MT（两段级联，ONNX int8） | 282 MB | 1.7 s | 216–486 ms | 0.6 GB | 快一倍，专名会崩：`Sherpa-ONNX → 斯巴-ONNX-斯 的` |

PC 对照（同 6 句 / 457 字符、4 线程）：OPUS 156.6 char/s，NLLB 118.6 char/s。

## 多端状态

仓库目前同时包含三条产品线，成熟度不同：

| 端 | 目录 | 现状 |
|---|---|---|
| **Android** | `android-app/` | **主力可用**。离线多模型转写 + 端侧/云端翻译，功能最完整，已覆盖构建、单测与真机回归流程。 |
| **Python 桌面工作台** | `app/`、`scripts/serve.py`、`static/` | **本地辅助 / 实验**。FastAPI + sherpa-onnx CPU 推理，适合在电脑上试用模型、对照效果；默认仅监听 `127.0.0.1`，绑定非回环地址时必须设置 `YUBI_WEB_TOKEN` 并在敏感接口通过 `Authorization: Bearer <token>` 或 `X-Yubi-Token` 鉴权。 |
| **iOS（SwiftPM）** | `ios-app/` | **核心引擎与单测就绪，暂未上架 App Store**。包含 `PlumeCore` / `PlumeEngine` 与 `swift test` 单测（CI 在 `macos-latest` 运行）；尚未提供完整上架 App 工程，App target 集成时需配置 `NSMicrophoneUsageDescription` 与 `PrivacyInfo.xcprivacy`。 |

## 架构

单 Activity + 四页（无 Fragment / ViewPager），业务与 UI 分开：

```mermaid
flowchart LR
    A["麦克风 / 音频文件 / 系统内录"] --> B["Dsp<br/>16 kHz 单声道 PCM"]
    B --> C["Silero VAD<br/>切语音段"]
    C --> P["Pipeline<br/>单 worker 线程"]
    P --> D["草稿轨<br/>最近 N 秒，滚动覆盖"]
    P --> E["定稿轨<br/>静音后整段落定"]
    D --> F["SherpaEngine<br/>sherpa-onnx OfflineRecognizer"]
    E --> F
    F --> G["定稿列表"]
    G --> H{"翻译引擎"}
    H -->|local-nllb / local-opus| I["OrtMt<br/>ONNX Runtime + 分句贪心解码"]
    H -->|gemini / google / mymemory| J["云端 HTTP"]
    G --> K["导出 TXT / SRT / 复制"]
```

线程只有两条：采集线程（AudioRecord / MediaCodec）和单 worker 线程（VAD + 推理 + 翻译串行），UI 只收结果。任何时刻只有一个模型实例，切模型会显式重建 recognizer。

### 五条不能违反的硬规则

踩出来的，不是风格偏好。改代码前先读 [`android-app/docs/PITFALLS.md`](android-app/docs/PITFALLS.md)。

1. **`OfflineRecognizer` / `Vad` 的 `AssetManager` 参数必须传 `null`。** 传非 null 会走 asset 分支，报 `Load '...tokens.txt' failed` 后**进程静默退出**——没有 Java 异常，logcat 只有一行 `sherpa-onnx: Read binary file`。
2. **语言的作用方式随模型不同。** Cohere / Whisper 是 per-stream `setOption("language", …)`（瞬时生效、不重建）；Canary 的语言是**构建期参数**（`srcLang`/`tgtLang`，切语言必须重建 recognizer）；Qwen 根本不接受语言参数。
3. **端侧翻译没有 KV-cache，必须按逗号分句解码**，并保留三条硬约束：近 8 token 重复惩罚 ÷1.15、输出长度 >4 且以 `。./？?！!` 结尾就早停、遇到 `{` 立即截断。少一条就退化成整段复读或吐出 ASS 字幕标签。
4. **Marian 的 `source.spm` piece 下标 ≠ `vocab.json` id。** 32000 个位置里只有 2 个碰巧相同。`SpmUnigram` 必须用导出 JSON 里的 `v` 字段（vocab id），用数组下标就是整段乱码。
5. **UI 只走 token。** 颜色在 `res/values(-night)/colors.xml`、尺寸在 `res/values/dimens.xml`、样式在 `res/values/themes.xml`、动态建视图用 `core/Ui.kt`。

## 第三方与许可

本仓库代码是 [Apache-2.0](LICENSE)。它站在这些项目上：

| 组件 | 许可 | 用途 |
|---|---|---|
| [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) | Apache-2.0 | 端侧 ASR 运行时（`app/libs/sherpa-onnx-2.0.3.aar`） |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime) | MIT | 端侧翻译推理 |
| [Silero VAD](https://github.com/snakers4/silero-vad) | MIT | 语音活动检测（`assets/silero_vad.onnx`） |
| Apache Commons Compress | Apache-2.0 | 解压 `.tar.bz2` 模型包 |

**模型权重不在本仓库内**，各自遵循发布方的许可——Cohere Transcribe、Whisper、Qwen3-ASR、NVIDIA Canary、NLLB-200、OPUS-MT 的条款不完全相同，商用前请逐一确认。

逐条落表（上游来源 / 许可类型 / 商用能否）：**[`docs/MODEL_LICENSES.md`](docs/MODEL_LICENSES.md)**。
一句话版本：NLLB-200 是 **CC BY-NC 4.0（不可商用）**；Canary 与 OPUS-MT 是 CC BY 4.0（商用需署名）；Cohere Transcribe / Whisper / Qwen3-ASR 是 Apache-2.0 系（Whisper turbo 模型卡为 MIT）。

## 名字

`Plume`（羽）+ `语笔`。说出来，落成字。

---

<details>
<summary><b>English</b></summary>

**Plume-语笔** is an offline, multilingual speech-to-text and translation workbench that runs entirely on an Android phone (arm64-v8a, Android 8.0+).

The pitch is deliberately narrow: no audio ever leaves the device, and it fits in your pocket. No account, no upload, no network — pick a model, download it, delete it whenever.

- **ASR**: sherpa-onnx with four hot-swappable models — Cohere Transcribe 2B (most accurate), Whisper Large-v3-Turbo (most stable), Qwen3-ASR (the only one with hotword biasing), NVIDIA Canary 180M Flash (147 MB, lowest memory).
- **Input**: microphone, audio files via MediaCodec, system playback capture via MediaProjection.
- **Segmentation**: Silero VAD with a two-track design — a rolling draft over the last N seconds, plus a committed sentence after silence.
- **Translation**: local NLLB-200 600M or an OPUS-MT cascade (ONNX int8, no network), or Gemini / Google / MyMemory if you accept the cloud. Local pairs are currently French → Chinese.
- **Export**: copy, TXT, SRT with timecodes.
- **Measured on Snapdragon 8 Elite**: Canary 180M at RTF 0.081–0.101 and 463–591 MB RSS; local NLLB translation 148–435 ms per clause at 2.4 GB RSS.

Everything above is an early-stage tool. It is not a replacement for a professional transcription service.

Apache-2.0 licensed. Model weights are not bundled and follow their own upstream licenses.

</details>
