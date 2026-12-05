# 测试与验证（TESTING）

## 1. 三个层级

| 层级 | 命令 | 覆盖 | 耗时 |
|---|---|---|---|
| 单元测试（JVM） | `gradle -p android-app :app:testDebugUnitTest` | 分词器、语言策略、模型表、导出、JSON、热词、tar 解压、翻译解析 | ~40 s |
| 构建验证 | `gradle -p android-app :app:assembleDebug` | 资源合并、Kotlin 编译、打包、jni 冲突 | 首次 1–2 min，增量 2–10 s |
| 真机验证 | 见下 | 识别 / 切模型 / 切语言 / 翻译 / 导出 | 手动 3–5 min，autotest 45 s |

## 2. 单元测试矩阵（9 套件 / 56 用例）

| 套件 | 用例 | 断言什么 |
|---|---|---|
| `GeminiTest` | 8 | 提示词三段拼接与标记、`responseSchema` 字段、`parseResponse` 对围栏/纯文本/坏 JSON 的处理、`retryable` 状态码 |
| `LangPolicyTest` | 8 | Cohere 恒锁、Whisper 看开关、Canary 四语 + 越界回落 fr、Qwen 不支持、`badge` 文案 |
| `ModelSpecsTest` | 6 | 必需文件清单（含 Cohere 的 `.data`、Canary 三文件）、Qwen 双目录名、`sizeText/summaryText`、四模型 tags |
| `SrtExportTest` | 6 | `HH:MM:SS,mmm`、双语 TXT/SRT、空行过滤、`Fmt.rtf/mb/clock` |
| `LocalMtTest` | 9 | `Engine.of` 规则、`requiredBytes`、`SpmUnigram` 编解码、`NllbBpe` 编解码与语言 token |
| `TokenizerFixtureTest` | 5 | 与官方 tokenizer 对拍：SPM encode/decode、NLLB encode/decode、语言 token id |
| `FreeTranslateParseTest` | 10 | 五引擎 id 归一化、`isLocal`、label/hint、Google/MyMemory URL 与响应解析 |
| `HotwordsTest` | 5 | 中英标点混排切分、术语夹缝、丢弃纯中文/过短/超长、逗号连接 |
| `TarBz2Test` | 1 | 真实 `.tar.bz2` 打包→解包→剥顶层目录 |

> `TokenizerFixtureTest` 的基准是 `app/src/test/resources/tokenizer_fixtures.json`（含 24 句法语/英语/中文的编码结果）。**改了分词器实现一定要重生成**，否则对拍会「假绿」。

## 3. 重新生成分词器基准

仓库根目录（`parakeet-fr-workbench/`）下：

```powershell
.venv\Scripts\python.exe scripts\gen_tokenizer_fixtures.py --kind all
```
它用官方 `transformers` / `sentencepiece` 对 `models/onnx/opus-*` 与 `models/onnx/llb-600m` 的词表跑一遍，输出到 `android-app/app/src/test/resources/tokenizer_fixtures.json`。同时会把 `spm_*.json`、`nllb_vocab.txt`、`nllb_merges.txt` 复制到同一目录。

## 4. 真机冒烟（手动，5 分钟）

```powershell
$adb = "D:\Android\Sdk\platform-tools\adb.exe"
& $adb install -r android-app\app\build\outputs\apk\debug\app-debug.apk
& $adb shell am force-stop com.yg.frenchasr
& $adb shell am start -n com.yg.frenchasr/.MainActivity
```

1. 模型页：状态胶囊是「已就绪」，模型名与标签正确，线程 chip 高亮 4。
2. 点「内置法语示例」→ 回转写页：草稿滚动、定稿逐条出现（14.4 s 音频预期 3 段）、每条有 `模型 · 语言` 与 RTF。
3. 翻译页：切一次引擎（本地 NLLB ↔ Gemini），回列表点某条「重试」或让自动翻译跑一遍。
4. 语言页/模型页：切一次语言（fr → en），确认提示文案随模型变化。
5. `adb logcat -d -t 200 | findstr /C:"FATAL EXCEPTION"` —— 应无输出。

## 5. autotest（无人值守跑分）

代码内置了一个自检开关：`MainActivity` 在 `onCreate`/`onResume` 检查 **intent extra `autotest`** 或 **`files/autotest.flag` 文件**，命中后加载完模型即自动跑 `内置法语示例`，并把过程写进 `files/autotest.txt`。

```powershell
$adb = "D:\Android\Sdk\platform-tools\adb.exe"
# 1) 触发
& $adb shell "run-as com.yg.frenchasr touch files/autotest.flag"
& $adb shell am force-stop com.yg.frenchasr
& $adb shell am start -n com.yg.frenchasr/.MainActivity
Start-Sleep -Seconds 45
# 2) 取日志
& $adb shell "run-as com.yg.frenchasr cat files/autotest.txt"
# 3) 收尾（别让下次启动又自动跑）
& $adb shell "run-as com.yg.frenchasr rm -f files/autotest.flag files/autotest.txt"
```

日志行的含义：

| 行 | 含义 |
|---|---|
| `BOOT ready=… model=… threads=…` | 启动时的状态快照 |
| `MODEL_READY model=… threads=… loadMs=… rssMB=…` | 模型加载完成，含耗时与内存 |
| `FINAL seg=起-止 sec=… ms=… rtf=… rssMB=… text=…` | 一段定稿，RTF 就是 `ms / (sec*1000)` |
| `MT_LOAD NLLB/OPUS ok=… ms=…` | 端侧翻译模型首次加载 |
| `MT_DBG …` | ONNX 翻译的调试行（只在该引擎启用 trace 时输出：`src/hid/step0`） |
| `TRANSLATION engine ms=… src=… mid=… text=…` | 一条翻译结果，`mid` 是 OPUS 的英文中间结果 |
| `SOURCE_DONE rssMB=…` | 音频播完 |

**切换被测模型**：写 `shared_prefs/french_asr.xml` 的 `settings_json`（见 `DATA_LAYOUT.md`），**先 `am force-stop` 再写**，然后触发 autotest。

## 6. 需要基准数字时看这些

真机（OnePlus PKX110 / Snapdragon 8 Elite / Android 17 / 4 线程 / 14.4 s 示例音频）：

| 模型 | load | 三段 ms / RTF | RSS 峰值 |
|---|---|---|---|
| Cohere 2B INT8 | 7.6 s | 1084/0.359 · 2146/0.351 · 818/0.339 | 3459 MB |
| Canary 180M INT8 | 0.76 s | 290/0.096 · 494/0.081 · 244/0.101 | 591 MB |
| Qwen3-ASR 0.6B | 4.9 s | 1261/0.418 · 2221/0.363 · 949/0.394 | 1795 MB |
| Whisper Turbo INT8 | 1.6 s | 3569/1.183 · 5366/0.877 · 2860/1.187 | 1716 MB |

端侧翻译（fr→zh，PC 4 线程，457 字符 / 6 句）：OPUS 156.6 char/s、RSS 632 MB；NLLB 118.6 char/s、RSS 2066 MB。

> 数字变了不一定是 bug（机型、温度、后台都会影响）；**数量级变化**才是。
