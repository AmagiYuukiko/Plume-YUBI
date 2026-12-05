# Plume-语笔 · 项目说明

> 这份文档讲「怎么做的、为什么这么做、代价是什么」。安装与使用写在根目录 [`README.md`](../README.md)，改代码前的硬性规则写在 [`android-app/docs/PITFALLS.md`](../android-app/docs/PITFALLS.md)。

## 0. 一句话与边界

一个 Android App：把「语音 → 文字 → 译文」的整条链路放在手机本地跑，音频不出设备。

**它做**：麦克风 / 音频文件 / 系统内录三种输入，四种可热切换的离线 ASR 模型，VAD 双轨断句，五套翻译引擎（两套在端侧），导出 TXT / SRT。

**它不做**：不说话人分离，不做流式字幕（首字要等 VAD 判静音），不带模型权重，不提供 release 签名，只支持 `arm64-v8a`。

代码规模：主代码 4,197 行 Kotlin（26 个文件），单测 9 个套件 / 56 个用例。

---

## 1. 约束从哪来

需求侧只有一条硬要求：**音频不能出设备**。这一条决定了后面几乎所有技术选择。

| 约束 | 后果 |
|---|---|
| 无网络也要能用 | 模型必须落地到手机；ASR 与翻译都得有端侧实现 |
| 手机内存有限（8–16 GB，App 可用 2–4 GB） | 模型体积与峰值 RSS 是第一筛选条件，不是准确率 |
| 手机是 arm64 + 没有 CUDA | 只能用 CPU int8 量化推理；GPU/NNAPI 加速没有接 |
| 模型比 APK 大两个数量级 | 模型不能进包，必须支持下载 / 侧载 / 删除 |
| 用户会换模型、换语言、换引擎 | 切换必须是运行时的，不能靠重装 App |

反过来说，**它不追求**：追上云端模型的准确率、处理长会议、多人对话、专业术语表。这些是另一类产品要做的事。

---

## 2. 系统总览

### 2.1 分层

```
┌──────────────────────────────────────────────────────────┐
│ UI        MainActivity（单 Activity）                      │
│           四页：转写 / 模型与输入 / 翻译 / 切句与参数        │
│           动态视图用 core/Ui.kt 的 token                    │
├──────────────────────────────────────────────────────────┤
│ 编排      asr/Pipeline.kt    VAD 切句 + 双轨（草稿 / 定稿）  │
│                           单 worker 线程串行处理            │
├──────────────────────────────────────────────────────────┤
│ 引擎      asr/SherpaEngine.kt   sherpa-onnx，唯一碰 ASR 的地方│
│           cloud/OrtMt.kt        ONNX Runtime，端侧翻译       │
│           cloud/GeminiClient / FreeTranslate   云端翻译      │
├──────────────────────────────────────────────────────────┤
│ 输入      audio/MicCapture      AudioRecord                │
│           audio/FileStreamer    MediaCodec 解码 + 重采样     │
│           audio/PlaybackCapture MediaProjection 内录        │
│           audio/CaptureService  前台服务                    │
├──────────────────────────────────────────────────────────┤
│ 纯逻辑    core/（无 Android 依赖，可纯 JVM 单测）            │
│           设置 / 模型表 / 语言策略 / 分词器 / 导出 / JSON / UI token │
└──────────────────────────────────────────────────────────┘
```

分层不是为了好看，是为了**让容易错的部分能写单测**。分词器、语言策略、SRT 格式、tar.bz2 解压、JSON —— 这些全部放在 `core/`，不碰 `Context`，所以 56 个用例能在没有设备的情况下跑完。

### 2.2 数据流

```mermaid
flowchart LR
    A["麦克风 / 文件 / 内录"] --> B["Dsp<br/>16 kHz 单声道 PCM"]
    B --> C["Silero VAD<br/>语音段切分"]
    C --> P["Pipeline<br/>单 worker 线程"]
    P --> D["草稿轨<br/>最近 N 秒滚动重解码"]
    P --> E["定稿轨<br/>静音后整段落定"]
    D --> F["SherpaEngine"]
    E --> F
    F --> G["定稿列表"]
    G --> H{"翻译引擎"}
    H -->|local-nllb / local-opus| I["OrtMt"]
    H -->|gemini / google / mymemory| J["云端 HTTP"]
    G --> K["复制 / TXT / SRT"]
```

「双轨」是这个 App 的核心交互：草稿轨只看最近 N 秒音频（默认 4 s 窗口），每次 VAD 判到一个语音片段就整段重新识别一次，覆盖上一次的草稿；定稿轨在静音超过阈值后把整句识别一次，落进列表并不再变化。

代价是算力翻倍（同一段音频被识别两次以上），好处是用户能在没说完时就看到文字，而不是等一整句结束。

### 2.3 线程

| 线程 | 干什么 | 数量 |
|---|---|---|
| 主线程 | UI、状态渲染 | 1 |
| 采集线程 | `AudioRecord.read` / `MediaCodec` 输出 → PCM 环形缓冲 | 1 |
| worker 线程 | VAD → 识别 → 翻译，串行 | 1 |
| 网络线程 | 云端翻译请求（`OkHttp` 异步） | 按需 |

worker 单线程是刻意的：sherpa-onnx 的 `OfflineRecognizer` 与 `OrtMt` 的 `OrtSession` 都不保证线程安全，串行最省心。代价是翻译会阻塞下一个片段的识别——端侧翻译单段 150–450 ms，体感可接受；云端请求慢时（>1 s）会看到草稿卡顿。

---

## 3. 关键决策

每条都是「有别的选项，但选了这个」。代价写在后面。

### 3.1 用 sherpa-onnx，不自建推理层

`app/libs/sherpa-onnx-2.0.3.aar`（49.98 MB）。

- **候选**：whisper.cpp / onnxruntime 自己拼 / Vosk / 各家 SDK。
- **理由**：它在同一个运行时里提供了 VAD、离线识别、多种模型家族（Transducer / CTC / Whisper / Canary / Qwen）的统一封装，换模型只是换配置对象。
- **代价**：AAR 自带一份 `libonnxruntime.so`（21.22 MB，静态链接并 strip 过），与端侧翻译需要的 ONNX Runtime 冲突。见 3.6。

### 3.2 单 Activity + 四个页面，不用 Fragment

- **候选**：Fragment + Navigation / ViewPager2 / 四个 Activity。
- **理由**：四个页面共享同一份运行状态（模型实例、Pipeline、定稿列表）。Fragment 的生命周期会让「切页是否重建引擎」变成一个需要反复验证的问题；单 Activity 下页面只是 `View` 的显隐，状态天然连续——识别中切页不打断，就是这条决策的直接收益。
- **代价**：`MainActivity.kt` 1,386 行，是全仓最大的文件；页面间共享的控件引用都在一个类里，靠命名和分区注释维持可读性。

### 3.3 模型不进 APK，改成「下载 + 侧载 + 可删」

- **理由**：四模型合计解压后约 4.8 GB，APK 不可能带。而且用户只需要一个。
- **实现**：`cloud/ModelManager.kt` 走 GitHub 直链 + HTTP Range 续传（`.part` 文件 + 断点），下完用 `core/TarBz2.kt`（纯 Kotlin 解 bzip2 + tar，可单测）解压到 App 私有目录。
- **代价**：首次使用要等 147 MB–1.6 GB；仓库里必须提供 `scripts/push_models_to_phone.ps1` 这条快得多的侧载路径；下载器的边界情况（取消、续传、磁盘满、解压中断）都得自己处理。

### 3.4 语言「按模型能力」处理，而不是统一 lock

四种模型对语言的支持方式完全不同：

| 模型 | 语言怎么生效 |
|---|---|
| Cohere 2B | per-stream `setOption("language", …)`，切语言不重建 |
| Whisper Turbo | 同上，且支持自动检测 |
| Canary 180M | **构建期参数**（`srcLang`/`tgtLang`），切语言必须重建 recognizer |
| Qwen3-ASR | 不接受语言参数，自动检测 |

把这三条路径统一成一个「语言锁开关」会直接产出错误结果（Canary 换语言不重建 = 继续用旧语言识别，且没有任何报错）。所以 `core/LangPolicy.kt` 用 `ModelKind` 分支，明确返回「这个模型支不支持锁、支持哪些语言、不支持时回落到哪个」。

### 3.5 端侧翻译做两套，让用户在体积与质量间选

| | OPUS-MT（两段级联） | NLLB-200 600M（单跳） |
|---|---|---|
| 权重 | 282 MB | 1.1 GB |
| 峰值 RSS | 0.6 GB | 2.4 GB |
| 速度（PC） | 156.6 char/s | 118.6 char/s |
| 专名 | 会崩 | 基本正确 |

OPUS 只有 fr→en、en→zh 两个方向，所以要串两段；少了 800 MB 权重，但专名（`Sherpa-ONNX`、`Clermont-Ferrand`）会被译成音节垃圾。NLLB 单跳、质量明显更好，代价是 decoder 里 1.0 GB 的词表 embedding 是 fp32（量化工具没有量化它），所以体积下不来。

两套都通过 `scripts/export_onnx_mt.py` 从 PyTorch 导出成 ONNX（encoder + decoder 分离，int8 动态量化），App 侧用 `cloud/OrtMt.kt` 逐 token 贪心解码。

### 3.6 自己打包 ONNX Runtime，而不是依赖 `onnxruntime-android`

这是整个工程最脏的一处，必须记住：

1. `onnxruntime-android` 与 sherpa AAR 都带 `lib/arm64-v8a/libonnxruntime.so` → 打包直接失败（`DuplicateRelativeFileException`）。
2. 想复用 sherpa 那份 → 不行：它没有导出 `OrtGetApiBase`，JNI 桥 `libonnxruntime4j_jni.so` 加载时报 `cannot locate symbol "OrtGetApiBase"`。
3. 最终做法：抽 `onnxruntime-android-1.32.0.aar` 里的 `classes.jar` 存成 `app/libs/onnxruntime-java-1.32.0.jar`（0.14 MB），把它的 `libonnxruntime.so`（34.63 MB）改名成 `libonnxrt_arm2.so` 放进 `jniLibs/`，JNI 桥的 `DT_NEEDED` 同步改成新名字（`scripts/patch_ort_so.py`，等长字符串替换）。两份 ORT 在同一个进程里共存，各用各的句柄。

**代价**：APK 里多 34.75 MB native 库；升级 ONNX Runtime 要重新 patch 且必须重新验证 JNI。

### 3.7 分词器自己实现，并且和官方逐 token 对拍

端侧不能用 Python 的分词器，所以 `core/SpmUnigram.kt`（SentencePiece unigram）与 `core/NllbBpe.kt`（NLLB 的 BPE，256,204 词表 + 514,098 条 merge）都是手写的。

手写分词器的失败模式是**静默出错**：不抛异常，只是 id 错，然后整段译文变成乱码。所以有 `TokenizerFixtureTest`：用官方 tokenizer 生成基准（`android-app/app/src/test/resources/tokenizer_fixtures.json`），再逐 token 对比。这个测试抓出过两个真 bug：

- SentencePiece 默认 normalization 是 `nmt_nfkc`，全角标点会被折成半角（不折就掉 `<unk>`）；
- Marian 的 `source.spm` piece 下标 ≠ `vocab.json` id —— 32,000 个位置里只有 2 个碰巧相同。用数组下标做 id 就是整段乱码。

### 3.8 解码加三条硬约束

端侧翻译没有 KV-cache（每次把整段已生成序列重新喂进 decoder），于是出现两个病：

- 输出了 EOS 却还在继续 → 整段复读（`音质仍然清晰而自然。 。 。 。 。`）；
- 走偏到训练数据里的字幕格式 → 吐出 `{\fn黑体\fs22}` 这类 ASS 标签。

现在的解法是三条硬约束 + 清洗（`scripts/mt_decode.py`、`cloud/OrtMt.kt` 两侧同一套）：

1. 最近 8 个 token 的重复惩罚 1.15；
2. 输出长度 > 4 且以 `。./？?！!` 结尾就早停；
3. 出现 `{` 立即截断。

外加**按逗号分句解码**——这不是优化，是正确性：整句解码时 NLLB 会「自认为说完了」提前吐 EOS，把后半句丢掉。

---

## 4. 代码地图

### 4.1 主代码（4,197 行）

| 文件 | 行 | 职责 |
|---|---|---|
| `MainActivity.kt` | 1386 | UI 编排、权限、三种输入源、定稿渲染、模型对话框、翻译触发 |
| `cloud/OrtMt.kt` | 279 | 端侧翻译引擎：加载 ONNX、分句、贪心解码、三条约束 |
| `audio/FileStreamer.kt` | 251 | 音频文件解码（MediaCodec）→ 16 kHz 单声道 PCM |
| `asr/SherpaEngine.kt` | 220 | 唯一碰 sherpa-onnx 的地方：建 recognizer、切模型、切语言、转写 |
| `core/MiniJson.kt` | 158 | 手写 JSON（不引 Gson，省 200 KB dex 与反射） |
| `asr/Pipeline.kt` | 155 | VAD 切句 + 草稿/定稿双轨 + worker 线程 |
| `cloud/ModelManager.kt` | 144 | 下载（Range 续传）、解压、校验、删除 |
| `core/ModelSpecs.kt` | 141 | 模型注册表：id / 文件名 / 体积 / 内存 / 语言 / 标签 |
| `core/SpmUnigram.kt` | 135 | SentencePiece unigram 编解码 |
| `cloud/GeminiClient.kt` | 133 | Gemini 翻译 + 上下文纠错 |
| `core/NllbBpe.kt` | 130 | NLLB BPE 编解码 |
| `cloud/FreeTranslate.kt` | 121 | Google / MyMemory 免费接口 |
| `audio/PlaybackCapture.kt` | 113 | MediaProjection 内录 |
| `core/Gemini.kt` | 107 | Gemini 请求/响应模型 |
| `core/LangPolicy.kt` | 104 | 每个模型的语言集合、锁定语义、回落规则 |
| `core/AsrSettings.kt` | 92 | 设置 schema + `sanitized()` + JSON 序列化 |
| `core/Ui.kt` | 85 | UI token 的 Kotlin 侧封装（dp / sp / 颜色 / 胶囊 / chip） |
| `core/FreeTranslateParse.kt` | 79 | 引擎 id / 名称 / 提示 / URL 与响应解析 |
| `core/SrtExport.kt` | 77 | SRT 生成 |
| `audio/MicCapture.kt` | 72 | AudioRecord 采集 |
| `audio/CaptureService.kt` | 65 | 内录前台服务 |
| `audio/Dsp.kt` | 53 | 重采样 / 单声道化 / 增益 |
| `core/TarBz2.kt` | 34 | bzip2 + tar 解压 |
| `core/Prefs.kt` | 33 | SharedPreferences 读写（单个 JSON 字符串） |
| `core/Hotwords.kt` | 30 | 热词表解析 |

### 4.2 资源

- `res/layout/`：5 个 —— `activity_main.xml`（壳：应用条 + 页面容器 + 底部导航）+ 四个 `page_*.xml`。
- `res/drawable/`：30 个，全部是 shape / layer-list / ripple，没有位图。
- `assets/`：`silero_vad.onnx`（643,854 B）+ `french_demo.wav`（460,878 B，edge-tts 合成，用于「内置示例」与 autotest）。

### 4.3 单测（9 套件 / 56 用例 / ~750 行）

| 套件 | 行 | 覆盖 |
|---|---|---|
| `TokenizerFixtureTest` | 121 | SPM 与 NLLB 分词器与官方逐 token 对拍 |
| `LocalMtTest` | 122 | 引擎规则、分词器边界、分句解码约束 |
| `LangPolicyTest` | 105 | 语言集合 / 锁定 / 回落 / 提示文案 |
| `ModelSpecsTest` | 90 | 模型注册表、必需文件、体积与标签文案 |
| `GeminiTest` | 87 | 请求构造与响应解析 |
| `FreeTranslateParseTest` | 81 | 五个引擎的 id / 名称 / URL / 解析 |
| `SrtExportTest` | 53 | 时间轴格式与空输入 |
| `TarBz2Test` | 48 | 解压 tar.bz2 fixture |
| `HotwordsTest` | 42 | 热词切分与去重 |

选这些的理由：它们的 bug 都不会抛异常，只会产出「看起来对但错」的结果。

---

## 5. 数据与契约

### 5.1 设置

单个 JSON 存在 `shared_prefs/french_asr.xml` 的 `settings_json` 键里，共 18 个字段，由 `core/AsrSettings.kt` 定义、`sanitized()` 做范围校正：

| 组 | 字段 |
|---|---|
| 模型 | `modelId`、`threads`（1/2/4/6/8，取最近邻） |
| 草稿 | `rollingPreview`、`previewIntervalMs`（200–1500）、`minPreviewSec`（0.2–3.0） |
| VAD | `vadThreshold`（0.1–0.9）、`vadMinSilence`（0.2–1.5）、`vadMinSpeech`（0.1–1.0）、`vadMaxSpeech`（5–25） |
| 语言 | `language`、`languageLock`、`prompt`（≤4000 字） |
| 翻译 | `autoTranslate`、`translateEngine`、`targetLang`、`geminiModel`、`contextSentences`（0–10）、`proxyUrl` |

**API Key 不在这个 JSON 里。** 它单独存在 `gemini_api_key` 键（`core/Prefs.kt` 的 `geminiKey`），另有一个 `gemini_key_remember` 开关控制是否落盘。原因是设置 JSON 会被整体覆盖写入、也会被用来做调试导出，Key 混进去容易泄漏。

两个东西也不在设置里：同步播放开关与播放速度（`1x / 2x / 4x`）是 UI 的瞬时状态，重启回到默认。

新增字段必须给默认值并在 `fromJson` 里容错（现在是 `s()` / `b()` / `i()` / `f()` 四个带 fallback 的取值函数），否则老用户升级后读到缺字段的 JSON 会崩。这是把所有设置塞进一个 JSON 的代价。

### 5.2 手机上的目录

```
/sdcard/Android/data/com.yg.frenchasr/files/
├── models/
│   ├── sherpa-onnx-*/          # ASR 模型目录（每个模型的必需文件见 ModelSpecs）
│   └── onnx/
│       ├── opus-fr-en/         encoder.int8.onnx · decoder.int8.onnx · spm_source.json · spm_target.json
│       ├── opus-en-zh/         同上
│       └── nllb-600m/          encoder.int8.onnx · decoder.int8.onnx · nllb_vocab.txt · nllb_merges.txt · nllb_meta.txt
├── downloads/                  # 下载中的 .part 与 .tar.bz2
└── autotest.flag               # 存在即冷启动跑内置示例，跑完自删
```

设置里存在「模型 id」而不是绝对路径——目录被删或改名，就自然变成「未安装」。

### 5.3 ONNX 模型的 I/O 签名

导出的四个模型统一是 encoder + decoder 两段：

| 模型 | encoder 输入 | encoder 输出 | decoder 输入 | decoder 输出 |
|---|---|---|---|---|
| Marian | `input_ids` `attention_mask` | `encoder_hidden_states` | `decoder_input_ids` `encoder_hidden_states` `encoder_attention_mask` | `logits` |
| NLLB | 同上 | 同上 | 同上 | 同上 |

必须记住的三个 id：

| 模型 | `decoder_start_token_id` | `pad` | `eos` | `vocab` |
|---|---|---|---|---|
| opus-fr-en | 59513 | 59513 | 0 | 59514 |
| opus-en-zh | 65000 | 65000 | 0 | 65001 |
| nllb-600m | 2（= eos） | 1 | 2 | 256206 |

Marian 的 `decoder_start` 不在 SentencePiece 里（`target.spm` 的 `pad_id()` 是 -1），必须从 `config.json` / `mt_meta.json` 取，导出脚本已把值写进 `spm_*.json` 的 `pad` 字段。

### 5.4 模型注册表字段

`core/ModelSpecs.kt` 里每个模型声明的：`id`、显示名、短名、目录名、必需文件列表、下载体积（packed MB）、解压体积、内存占用、tags（给卡片用的标签）、tagline、能力描述、下载 URL。加模型要动的地方见 `android-app/AGENTS.md` 第 4 节的表格。

---

## 6. 性能

真机 OnePlus PKX110（Snapdragon 8 Elite，Android 17），4 线程。

| 模型 | 加载 | RTF | 峰值 RSS |
|---|---|---|---|
| Canary 180M Flash INT8 | 757 ms | 0.081–0.101 | 463 → 591 MB |
| Whisper Large-v3-Turbo INT8 | ~2 s | 0.88–1.19 | ~1.7 GB |
| Qwen3-ASR INT8 | ~2 s | — | ~1.7 GB |
| Cohere Transcribe 2B INT8 | ~2.5 s | — | 2.1–3.5 GB |

端侧翻译（同机）：NLLB 1.1 GB 权重、加载 5.7 s、单段 148–435 ms、峰值 2.4 GB；OPUS 282 MB、加载 1.7 s、单段 216–486 ms、峰值 0.6 GB。

瓶颈在哪：

- **首字延迟 0.7–1.3 s**：等 VAD 判静音 + 非流式模型整段推理。这是架构决定的，不是调参能解决的。
- **推理时间随句长超线性**：没有 KV-cache，第 n 个 token 要把前 n 个重跑一遍。
- **内存是硬门槛**：Cohere 需要 3.5 GB，中低端机会被系统杀掉；端侧 NLLB 与 Cohere 同时用时接近 6 GB。

---

## 7. 失败模式

这些是「踩过、修过、还会再踩」的清单，全部有对应处理：

| 现象 | 根因 | 处置 |
|---|---|---|
| 加载模型后进程静默退出，logcat 只有 `sherpa-onnx: Read binary file` | `AssetManager` 传了非 null，走了 asset 分支 | 一律传 `null`，用绝对路径 |
| 换语言后识别结果还是旧语言，无报错 | Canary 语言是构建期参数，没重建 recognizer | `SherpaEngine.ensure()` 里比较 language，变了就重建 |
| 译文变成整段复读 | 没有 KV-cache，模型对早期 token 极敏感，走偏后不肯停 | 三条硬约束 + 分句解码 |
| 译文里冒出 `{\fn黑体…}` | 模型漂到训练数据里的字幕格式 | 出现 `{` 立即截断 + 正则清洗 |
| 译文整段乱码（`喜,欢迎 来到这本笔录`） | 用 `source.spm` 数组下标当 vocab id | 用导出 JSON 的 `v` 字段 |
| 打包失败 `DuplicateRelativeFileException` | 两份 `libonnxruntime.so` | 一份改名 + patch `DT_NEEDED`（见 3.6） |
| 运行时报 `cannot locate symbol "OrtGetApiBase"` | 复用了 sherpa 静态链接的 so | 用 ORT 官方那份 |
| 老用户升级后崩溃 | 新字段在旧 JSON 里不存在 | `fromJson` 必须容错 + 默认值 |

---

## 8. 构建与发版

```powershell
# 单测（纯 JVM，无需设备，约 22 s）
.\android-app\gradlew.bat "-Dorg.gradle.java.home=<JDK21路径>" -p android-app :app:testDebugUnitTest

# 出包
.\android-app\gradlew.bat "-Dorg.gradle.java.home=<JDK21路径>" -p android-app :app:assembleDebug

# 发版：一次改齐 6 处版本号 → 跑测试 → 出 dist/Yubi-arm64-v<版本>.apk
.\scripts\release.ps1 -Version 1.7.0 -Notes "…"
```

两个环境前提：JDK 21（`JAVA_HOME`，或像上面这样用 `-Dorg.gradle.java.home` 临时指定；仓库不写死本机路径），以及 `android-app/local.properties` 里的 `sdk.dir=<Android SDK>`（模板见 `android-app/local.properties.example`）。首次构建会下载 Gradle 8.11.1 与依赖。

`scripts/release.ps1` 存在的原因：版本号散在 `build.gradle.kts`、`CHANGELOG.md`、`AGENTS.md`、`AGENT_STATE.json`、`README.md`、`make_handoff_zip.ps1` 六个地方，手改必漏，漏了就是「仓库说 1.6.2、APK 里是 1.6.1」。细节见 [`android-app/docs/RELEASE.md`](../android-app/docs/RELEASE.md)。

仓库里几个不能删的东西：`app/libs/sherpa-onnx-2.0.3.aar`、`app/libs/onnxruntime-java-1.32.0.jar`、`app/src/main/jniLibs/arm64-v8a/` 下两个 so。

---

## 9. 不做的事

写在前面，避免被当成 bug 提：

- 不做流式 ASR。要实时字幕得换 streaming 模型，那是另一套架构。
- 不做说话人分离。
- 不做 release 签名。现在是 debug 签名，覆盖安装不清数据，换签名必须卸载重装。
- 不支持 x86 / 模拟器。native 库只打 `arm64-v8a`。
- 端侧翻译只接了法语→中文。NLLB 权重本身覆盖多语对，但 UI 没接。
- 不做术语库。提示词与热词只是给模型一点上下文，效果有限。

## 10. 后面能做

按「性价比」排序，不是承诺：

1. 流式模型（sherpa-onnx streaming zipformer）消掉首字延迟；
2. NLLB 词表 embedding 量化，把 1.1 GB 压到 0.6 GB 左右；
3. 端侧翻译接更多语对（NLLB 只需换 `src_lang` / `tgt_lang` token）；
4. 说话人分离；
5. release keystore + CI（自托管 runner 跑真机 autotest）。

---

## 11. 许可

代码 Apache-2.0。依赖见根目录 README 的第三方表。**模型权重不在仓库内**，Cohere / Whisper / Qwen3-ASR / Canary / NLLB / OPUS-MT 各自遵循上游条款，商用前逐一确认。
