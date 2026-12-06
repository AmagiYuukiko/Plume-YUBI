# 文件地图（FILE_MAP）

> 行数取 v1.6.1 快照。改文件前先在这里确认它属于哪一层——`core/` 里的东西应该不依赖 Android 框架（除了 `Context`），这样才能单测。

## 入口与界面

| 文件 | 行 | 职责 | 改它的风险 |
|---|---|---|---|
| `java/com/yg/frenchasr/MainActivity.kt` | 1360 | 唯一 Activity：`onCreate` 装配 → `initPages()` 四页 → `bindViews/bindSettings/bindModelList` 事件绑定 → 三种输入源 → `Pipeline.Listener` 四个回调 → 定稿渲染与翻译（`translateJobs` 可取消）→ 云端翻译隐私确认 → 导出/复制/清空 → 内存与状态轮询 → `autotest` 自检。模型管理对话框已拆到 `ui/ModelDialogView.kt` | 高。改渲染前先看 `core/Ui.kt` 的 token；改设置流必须走 `saveSettings()`；`applySettingsToUi()` 回填期间 `syncingUi=true`，监听器里别做隐私弹窗/存盘 |
| `res/layout/activity_main.xml` | 173 | 应用条（`tvTitle/tvSub/tvState`）+ `pageHost`（四个 `<include>`）+ `navBar`（四项各含 icon+label） | 中。ID 是 Kotlin `findViewById` 的契约 |
| `res/layout/page_transcribe.xml` | 189 | 转写页：英雄区（`etDraft` 草稿、`pbLevel` 电平、`tvInfer/tvRtf/tvMem` 指标、`btnFlush/btnCopy/btnClear/btnTxt/btnSrt`）+ 定稿列表 `listFinals` | 中 |
| `res/layout/page_models.xml` | 299 | 模型与输入页：模型卡（`tvModel/tvModelHint/btnManageModels/btnReloadModel`）+ 线程 chips `rowThreads` + 输入卡（`btnMic/btnFile/btnSystem/btnSample/btnPickFile/chkPlaySound/spSpeed`）+ 语言与术语卡（`swLangLock/rowLangQuick/spLang/tvLangNote/etPrompt/tvPromptSupport`） | 中 |
| `res/layout/page_lang.xml` | 176 | 翻译页：`swAutoTranslate`、`spEngine/spTarget/spGeminiModel`、`sbCtx`、`etKey/etProxy`、`btnTestGemini`、`tvGeminiState` | 中 |
| `res/layout/page_params.xml` | 114 | 切句与参数页：`swRolling`、`sbPreview/sbVadThr/sbVadSil/sbVadMax` 与四个数值标签 | 低 |
| `res/values/themes.xml` | 299 | 全部样式：`Card/HeroPanel/PageTitle/CardTitle/SectionLabel/Btn*/Chip/Pill/Input/FieldWrap/Seek/SettingRow/NavItem/NavLabel…` | 中。样式里改字号会影响所有页 |
| `res/values/colors.xml` + `values-night/colors.xml` | 55 / 47 | 亮 / 暗两套语义色（`bg/surface/surface_alt/line/text/text_soft/text_dim/accent/ok/warn/err` 各带 `_soft`） | 低 |
| `res/values/dimens.xml` | 63 | 间距栅格 `space_1..8`、圆角、控件高度、字号 `fs_*` | 低。字体放大要改这里，不要改样式 |
| `res/values/strings.xml` | 8 | `app_name`（= `语笔`）、四个 `tab_*` | 低 |
| `java/com/yg/frenchasr/ui/ModelDialogView.kt` | 348 | 模型管理对话框（从 MainActivity 整块搬出）：`show()` 卡片列表、`modelRow()` 详情折叠、`bindDownload()` 下载/取消/重试、`uiButton()` 按钮工厂。通过 `onUseModel/onInstalledChanged/onToast` 与 Activity 解耦 | 中。文案与 token 与旧对话框逐一对应；不要在这里直接写 `settings`，一律走 `settings()` 回调 |
| `res/drawable/*` | 11–48 各 | 卡片/按钮/胶囊/字段/电平条背景、四个导航图标、启动图标三层、通知栏小图标 | 改启动图标要同时动 `ic_launcher_background/foreground/monochrome` 与 `mipmap-anydpi-v26/*` |

## 推理与音频

| 文件 | 行 | 职责 | 关键点 |
|---|---|---|---|
| `asr/SherpaEngine.kt` | 249 | 唯一碰 sherpa-onnx 的类：`ensure()` 决定是否重建、`build()` 四分支装配、`transcribe()` 推理、`makeVad()`、`release()` | `AssetManager` 必须传 `null`；语言/热词的重建条件见 ARCHITECTURE §5 |
| `asr/Pipeline.kt` | 174 | VAD 切句 + 双轨 + 单线程 worker + 预览调度器；`Listener` 四个回调 | `vad.front` 先复制再 `pop()`；`finalBusy/previewBusy` 是防堆积闸门 |
| `audio/Dsp.kt` | 59 | `pcm16ToFloat` / `floatToPcm16` / `downmixToMono` / `resample`（线性）/ `normalize` | 全 FloatArray 接口，别混 ShortArray |
| `audio/MicCapture.kt` | 80 | `AudioRecord` 16 kHz mono，CHUNK=1600（100 ms） | 需要 `RECORD_AUDIO` |
| `audio/FileStreamer.kt` | 276 | 音频文件：WAV 直读（自写 RIFF 解析）+ `MediaExtractor/MediaCodec` 解码 → `Dsp` 转 16k → 按 1x/2x/4x 节奏推送；可选同步播放 | `RawWav` 是 public（曾被 `private` 卡住编译） |
| `audio/PlaybackCapture.kt` | 124 | `AudioPlaybackCaptureConfiguration`（API 29+）系统内录；5 秒没数据就提示「可能不允许被内录」 | 需要 `MediaProjection` 授权 |
| `audio/CaptureService.kt` | 75 | 前台服务 + 通知（channel `capture`，小图标 `ic_stat_plume`，`FOREGROUND_SERVICE_TYPE_MICROPHONE`） | 通知图标不能用彩色 launcher 图标 |

## 云端 / 端侧翻译

| 文件 | 行 | 职责 |
|---|---|---|
| `cloud/OrtMt.kt` | 325 | 端侧翻译：`Engine{NONE,OPUS,NLLB}`、`ensure()` 建会话、`translate()` 编码→encoder→逐 token 解码、`splitClauses()`、`runStage()` 三条硬约束 |
| `cloud/HttpClient.kt` | 127 | 云端 HTTP 公共层：`parseProxy()`（纯函数，单测覆盖）、`toProxy()`、`open()`、`get()`、`postJson()`；GeminiClient 与 FreeTranslate 共用 |
| `cloud/GeminiClient.kt` | 126 | Gemini REST：`translate()`（429/5xx 重试 1 次，协程 `delay`）、`testConnection()`、`extractText()` 从 candidates 里挖文本；连接走 `HttpClient` |
| `cloud/FreeTranslate.kt` | 110 | Google 免费端点 / MyMemory REST，同样支持代理与探测；连接走 `HttpClient` |
| `cloud/ModelManager.kt` | 207 | 模型下载（Range 续传 `.part`、**每轮读循环检查取消**、取消即断开并保留 `.part`）、解压（委托 `core/TarBz2`、`renameTo` 失败抛 `IOException`）、`Status/Job`、删除、`urlOf` |

## 纯 Kotlin（可单测）

| 文件 | 行 | 职责 |
|---|---|---|
| `core/AsrSettings.kt` | 101 | 全部可调参数（`autoTranslate` **默认 false**）+ `sanitized()`（线程吸附 1/2/4/6/8、范围钳制、模型/语言校正）+ `toJson/fromJson`；派生 `model/kind/langDecision/engineLanguage/hotwords` |
| `core/ModelSpecs.kt` | 163 | 四个模型的注册表：`id/label/short/kind/dirNames/required/packedMb/unpackedMb/ramMb/lockedLanguages/promptSupport/tags/tagline/note` + `resolve/isComplete/sizeText/summaryText/abilityText` |
| `core/LangPolicy.kt` | 118 | `ModelKind` + 每模型的语言集（`langsFor/quickFor`）+ `lockSupported` + `effective()`（Cohere 恒锁、Whisper 看开关、Canary 恒锁且越界回落 fr、Qwen 不支持）+ `badge()` |
| `core/SpmUnigram.kt` | 154 | sentencepiece unigram 编码/解码（Marian 用）；**id 取 JSON 的 `v` 字段** |
| `core/NllbBpe.kt` | 147 | NLLB 的 BPE：256k 词表 + 514k merges，`encode/decode/languageId` |
| `core/Gemini.kt` | 123 | Gemini 提示词模板（背景/前文/待处理三段）、`requestBody`（带 responseSchema）、`parseResponse`、`endpoint`、`retryable` |
| `core/FreeTranslateParse.kt` | 106 | 五个翻译引擎 id 与文案、URL 构造、Google/MyMemory 响应解析、`isLocal` |
| `core/SrtExport.kt` | 88 | `FinalLine` + `SrtExport.toSrt/toTxt`（单语/双语）+ `Fmt.rtf/mb/speed/clock` |
| `core/Hotwords.kt` | 37 | 从提示词里抽热词（切分/过滤 CJK/长度与词数限制/去重/上限 60） |
| `core/MiniJson.kt` | 173 | 自写 JSON 解析与序列化（不依赖 org.json，便于 JVM 单测） |
| `core/Ui.kt` | 104 | UI token 出口：`dp/dim/textSize/color`、`Tone`、`pill()`、`chipText()`、`statusWithNote()`、`labelValue()` |
| `core/Prefs.kt` | 53 | SharedPreferences 封装：`settings_json` + `gemini_api_key` + `cloud_translate_consented` + `maskedKey()` |
| `core/TarBz2.kt` | 39 | `.tar.bz2` 解压（剥顶层目录），纯 JVM |

## 构建与配置

| 文件 | 说明 |
|---|---|
| `app/build.gradle.kts` | namespace/applicationId `com.yg.frenchasr`、compileSdk 35、minSdk 26、`abiFilters += "arm64-v8a"`、`packaging.jniLibs.useLegacyPackaging=false`、依赖 `files("libs/*.aar")` 与 `files("libs/*.jar")` |
| `build.gradle.kts` / `settings.gradle.kts` | AGP 8.7.3 + Kotlin 2.0.21；仓库用阿里云镜像 + google() + mavenCentral() |
| `gradle.properties` | `-Xmx3072m`、`parallel/caching/daemon`、`android.useAndroidX`；**不含** `org.gradle.java.home`（本机路径不入库，用 `JAVA_HOME` 或 `-Dorg.gradle.java.home=<jdk-21>` 指定） |
| `local.properties` | `sdk.dir=D:\\Android\\Sdk`（**单行**，已被 `.gitignore` 忽略）；模板见 `local.properties.example` |
| `gradlew` / `gradlew.bat` / `gradle/wrapper/` | Gradle 8.11.1 wrapper，别人 clone 后可直接 `./gradlew :app:assembleDebug` |
| `.gitignore` / `.gitattributes` | 排除 `build/`、`.gradle/`、`.kotlin/`、`local.properties`；二进制（`*.so`/`*.aar`/`*.jar`/`*.onnx`/`*.png`）标记为 binary，`*.ps1`/`*.bat` 固定 CRLF |
| `app/src/main/AndroidManifest.xml` | 权限、`application`(largeHeap, icon/roundIcon, FileProvider)、`MainActivity`、`CaptureService`(microphone\|mediaProjection) |
| `app/src/main/assets/` | `silero_vad.onnx`（643,854 B）、`french_demo.wav`（460,878 B，14.4 s）——只放这两个，模型不进包 |
| `app/libs/` | `sherpa-onnx-2.0.3.aar`、`onnxruntime-java-1.32.0.jar`、`onnxruntime-java-1.28.0.jar`（历史遗留，可删） |
| `app/src/main/jniLibs/arm64-v8a/` | `libonnxrt_arm2.so`（ORT 1.32 改名后的本体）、`libonnxruntime4j_jni.so`（JNI 桥，DT_NEEDED 已改指向上面那个） |

## 测试

| 文件 | 用例 | 覆盖 |
|---|---|---|
| `core/GeminiTest.kt` | 8 | 提示词三段拼接、responseSchema、JSON 解析/围栏剥离、错误重试判定 |
| `core/LangPolicyTest.kt` | 8 | Cohere 强制锁、Whisper 开关、Canary 四语与回落、Qwen 不支持、徽章文案 |
| `core/ModelSpecsTest.kt` | 6 | 四模型必需文件、Cohere 的 `.data`、Qwen 双目录、体积/内存/标签/摘要文案 |
| `core/SrtExportTest.kt` | 6 | 时间戳、双语 TXT/SRT、空行过滤、`Fmt` 格式化 |
| `core/LocalMtTest.kt` | 9 | `OrtMt.Engine.of`、所需体积、`SpmUnigram`/`NllbBpe` 编解码与语言 token |
| `core/TokenizerFixtureTest.kt` | 5 | 与官方 tokenizer 逐句对拍（SPM 24 句 / NLLB 24 句后失效→现在 5 用例覆盖 encode/decode/eos） |
| `core/FreeTranslateParseTest.kt` | 10 | 五引擎 id、`isLocal`、label/hint、URL 与响应解析 |
| `core/HotwordsTest.kt` | 5 | 切分、术语混排、丢弃规则、逗号连接 |
| `core/TarBz2Test.kt` | 1 | 真实 tar.bz2 打包→解包→剥顶层目录 |
| `cloud/HttpClientTest.kt` | 9 | 代理串解析（裸 `host:port`、带 scheme、缺端口、userinfo、畸形串回落直连）与 `Proxy` 构造 |
| `core/SettingsDefaultsTest.kt` | 5 | `autoTranslate` 默认 false、老 JSON 缺键回落、默认值往返、本地 MT 体积文案对齐 README |
| `test/resources/` | — | `spm_*.json`、`nllb_vocab.txt`、`nllb_merges.txt`、`tokenizer_fixtures.json`（对拍基准，体积大但必需） |
