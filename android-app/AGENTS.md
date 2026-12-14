# AGENTS.md — 语笔（Android 端侧法语转写 / 翻译工作台）

> 给接手这个工程的 agent 的第一份文件。读完这一页，你应该知道：怎么跑起来、代码怎么分层、哪些地方不能碰、改一个东西要动哪几个文件、改完怎么证明它没坏。

## 0. 一句话定位

纯端侧的 Android App：把「麦克风 / 音频文件 / 系统内录」的音频用 sherpa-onnx 上的 ASR 模型转成法文，再按需翻译成中文。**所有识别在手机本地完成**，翻译可以选云端（Gemini / Google / MyMemory）或纯端侧（OPUS-MT 两段级联 / NLLB-600M）。

- 包名 `com.yg.frenchasr`，应用名 `语笔`，当前版本 `2.0.0`（versionCode 10）
- 单 Activity + 四个页面（转写 / 模型与输入 / 翻译 / 切句与参数），**没有 Fragment / ViewPager / 多 Activity**
- Kotlin 2.0.21 / AGP 8.7.3 / compileSdk 35 / minSdk 26 / 只打 `arm64-v8a`
- 代码规模：主代码约 4.7k 行 Kotlin（`MainActivity.kt` 1360 行，模型管理对话框已拆到 `ui/ModelDialogView.kt` 348 行）+ 约 1.2k 行单测；9 个套件 56 个用例（本页快照）+ 新增 `cloud/HttpClientTest`、`core/SettingsDefaultsTest`，另有并行新增的 `asr/`、`audio/` 套件

## 1. 三十秒跑起来

```powershell
# 构建（需要 JDK 21；仓库不写死本机路径，用 JAVA_HOME 或 -Dorg.gradle.java.home 指定）
#   通用写法：.\gradlew.bat :app:assembleDebug     （仓库带 wrapper，首次会下载 Gradle 8.11.1）
#   本机写法（SDK 在 D:\Android）：
D:\Android\gradle-8.11.1\bin\gradle.bat "-Dorg.gradle.java.home=D:\Android\jdk-21" -p <repo>\android-app :app:assembleDebug

# 单元测试（纯 JVM，不需要设备）
D:\Android\gradle-8.11.1\bin\gradle.bat "-Dorg.gradle.java.home=D:\Android\jdk-21" -p <repo>\android-app :app:testDebugUnitTest

# 装机
D:\Android\Sdk\platform-tools\adb.exe install -r <repo>\android-app\app\build\outputs\apk\debug\app-debug.apk
```

- `local.properties` 里必须是 `sdk.dir=D:\\Android\\Sdk`（单行，反斜杠要转义）。若 SDK 在别处，改这一行。
- 首次构建会从阿里云 / Google 镜像拉依赖，`app/libs/` 下两个本地 jar 不要删：
  - `sherpa-onnx-2.0.3.aar`（ASR 引擎 + 自带 `libonnxruntime.so`）
  - `onnxruntime-java-1.32.0.jar`（端侧翻译用的 Java 绑定，native 走改名后的 `libonnxrt_arm2.so`）
- Windows 下 `adb` 可能因为 `%TEMP%\adb.log` 权限失败，先把 `$env:TMP`/`$env:TEMP` 指到一个可写目录再启动 `adb start-server`。

## 2. 目录与分层

```
android-app/
├── AGENTS.md                  ← 你正在读的
├── docs/                      ← 架构、文件地图、改造配方、坑、测试、数据布局、机器可读快照
├── app/src/main/java/com/yg/frenchasr/
│   ├── MainActivity.kt         UI 编排 + 权限 + 三种输入源 + 定稿渲染 + 翻译隐私确认（最大文件）
│   ├── ui/ModelDialogView.kt   模型管理对话框（卡片列表 / 断点下载 / 取消 / 删除 / 切换）
│   ├── asr/SherpaEngine.kt     模型加载/重建/推理，唯一碰 sherpa-onnx 的地方
│   ├── asr/Pipeline.kt         VAD 切句 + 双轨（草稿/定稿）+ 单线程 worker
│   ├── audio/                  Dsp、MicCapture、FileStreamer、PlaybackCapture、CaptureService
│   ├── cloud/                  OrtMt（端侧翻译）、HttpClient（代理/GET/POST 公共层）、GeminiClient、FreeTranslate、ModelManager（下载/解压）
│   └── core/                   纯 Kotlin / 可单测：设置、模型表、语言策略、分词器、导出、JSON、UI token
└── app/src/test/java/com/yg/frenchasr/{core,cloud,asr,audio}/   单测套件
```

详细职责、线程模型、数据流见 `docs/ARCHITECTURE.md`；每个文件一句话说明见 `docs/FILE_MAP.md`。

## 3. 五条必须遵守的硬规则

1. **`OfflineRecognizer` / `Vad` 的 `AssetManager` 参数必须传 `null`。** 模型在外部存储用绝对路径加载，传非 null 会让 sherpa 走 asset 分支，报 `Load '...tokens.txt' failed` 后进程静默退出（无 Java 异常，logcat 只有 `sherpa-onnx: Read binary file` 一行）。
2. **语言的作用方式随模型不同**：Cohere / Whisper 是 per-stream `stream.setOption("language", …)`（瞬时生效，不重建）；**Canary 是构建期参数**（`srcLang`/`tgtLang`，切语言必须重建 recognizer）；Qwen 不支持锁语言。改动这块先读 `core/LangPolicy.kt` 与 `asr/SherpaEngine.ensure()`。
3. **端侧翻译（ONNX MT）没有 KV-cache，必须按逗号分句解码**，并保留三条硬约束（近 8 token 重复惩罚 1.15、以 `。./？?！!` 结尾且长度 >4 就早停、遇到 `{` 立即截断）。删掉任何一条都会退化成整段复读或吐出 ASS 字幕标签。
4. **Marian 的 `source.spm` piece 下标 ≠ `vocab.json` id。** `core/SpmUnigram.kt` 用的是导出 JSON 里的 `v` 字段（vocab id），不是数组下标。用错就是整段乱码（`喜,欢迎 来到这本笔录`）。
5. **UI 只走 token**：颜色 `res/values(-night)/colors.xml`、尺寸 `res/values/dimens.xml`、字号与控件样式 `res/values/themes.xml`、Kotlin 侧动态建视图用 `core/Ui.kt`。不要在 Kotlin 里写 `setTextSize(12f)` 或 `Color.parseColor("#...")`。

## 4. 改一个东西，要动哪几个文件

| 想做的事 | 动这里 |
|---|---|
| 加 / 换一个 ASR 模型 | `core/ModelSpecs.kt`（注册表）→ `core/LangPolicy.kt`（`ModelKind` + `langsFor/quickFor/lockSupported/effective`）→ `asr/SherpaEngine.kt`（`ensure` 的重建条件 + `build` 分支 + `transcribe` 的语言处理）→ `ModelSpecsTest` / `LangPolicyTest` → `scripts/push_models_to_phone.ps1` 的 `$catalog` |
| 加一个翻译引擎 | `core/FreeTranslateParse.kt`（id / label / hint / `isLocal` / URL 与解析）→ `MainActivity.kt` 的 `translate()` 分支 → `FreeTranslate.kt` 或新建 client → `FreeTranslateParseTest` |
| 加一个页面 | `res/layout/page_xxx.xml` → `activity_main.xml` 里加 `<include>` → 底部导航四项变五项 → `MainActivity.initPages()/setPage()` 的数组与标题 → `strings.xml` 的 `tab_xxx` |
| 调卡片 / 列表样式 | `res/values/themes.xml` 的样式 + `core/Ui.kt`，最后才是 `MainActivity.renderFinal()/modelRow()` |
| 改 VAD / 草稿参数 | `core/AsrSettings.kt`（字段 + `sanitized()` + `toJson/fromJson`）→ `res/layout/page_params.xml` → `MainActivity` 的绑定与 `Pipeline` 的读值 |
| 动下载 / 解压 | `cloud/ModelManager.kt`（Range 续传 + `.part` + `BZip2CompressorInputStream`）、`core/TarBz2.kt`（纯解压，可单测） |
| 升版本 / 发版 | 一条命令：`.\scripts\release.ps1 -Version 1.7.0 -Notes "…"`（自动改 9 处版本引用 + 跑单测与构建 + 出 `dist\Yubi-arm64-v<版本>.apk`），细节见 `docs/RELEASE.md` |

完整配方（含代码骨架）见 `docs/COOKBOOK.md`。

## 5. 验证标准（别只看「编译过了」）

1. `:app:testDebugUnitTest` 全绿（用例数随套件增长，以 `docs/FILE_MAP.md` 测试表为准）。
2. `:app:assembleDebug` 成功，`adb install -r` 成功。
3. 装机后**至少**跑一次「内置法语示例」：四段 VAD 能切出来、草稿滚动、定稿出现、模型标签与语言码正确、译文出现。
4. `adb logcat` 里没有 `FATAL EXCEPTION`，也没有 `sherpa-onnx: Load ... failed`。
5. 切一次模型、切一次语言、切一次翻译引擎——这三条覆盖了 90% 的回归面。

无人值守的跑分套路（设备端自动化）见 `docs/TESTING.md` 的 `autotest` 一节。

## 6. 已知限制（不是 bug，别去"修"）

- Whisper 在手机上约 1 倍实时（RTF 0.88–1.19），只适合事后精修；Cohere 准但吃 3.5 GB 内存。
- 首个字有 0.7–1.3 s 延迟（VAD 等静音 + 非流式模型），不是流式 ASR。
- Canary 准确度明显低于 Cohere（`entièrement → tirement`、`claire → pierre`），定位是省内存的兜底档。
- 端侧翻译 OPUS-MT 的 en→zh 段遇到专名会崩（`Sherpa-ONNX → 斯巴 - ONNX - 斯 的`），要质量选 NLLB。
- NLLB/OPUS 都只做 fr→zh，反向与其它语对没做。
- 没有说话人分离、没有 release 签名（debug 签名分发）、只支持 arm64。

## 7. 继续读

- `docs/ARCHITECTURE.md` — 数据流、线程模型、状态归属
- `docs/FILE_MAP.md` — 逐文件职责
- `docs/COOKBOOK.md` — 七种常见改造的完整步骤
- `docs/PITFALLS.md` — 踩过的坑与根因（**改代码前必读**）
- `docs/TESTING.md` — 测试矩阵、fixture 重生成、真机 autotest
- `docs/DATA_LAYOUT.md` — 手机上的目录、SharedPreferences schema、模型/ONNX 文件清单
- `docs/RELEASE.md` — 发版：升哪个号、一条命令出包、git tag / Release、三类内容层翻车点
- `docs/AGENT_STATE.json` — 机器可读快照（版本、模型 id、路径、命令）
- `CHANGELOG.md` — 版本与变更
