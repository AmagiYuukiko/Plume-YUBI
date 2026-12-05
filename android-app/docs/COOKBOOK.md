# 改造配方（COOKBOOK）

每个配方都给「改哪几个文件 + 骨架代码 + 怎么验证」。骨架里的参数名与真实代码一致，可直接抄。

---

## 配方 1：新增一个 ASR 模型

以加 `SENSEVOICE` 为例（sherpa-onnx 有 `from_sense_voice`）。

**① `core/ModelSpecs.kt`**

```kotlin
val SENSEVOICE = ModelSpec(
    id = "sense-voice",
    label = "SenseVoice Small INT8",
    short = "SenseVoice",
    kind = ModelKind.QWEN,              // 先沿用，或新增 ModelKind.SENSE
    dirNames = listOf("sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"),
    required = listOf("model.int8.onnx", "tokens.txt"),
    packedMb = 250, unpackedMb = 300, ramMb = 700,
    lockedLanguages = false,
    promptSupport = "none",
    tags = listOf("多语", "700MB"),
    tagline = "中英日韩粤一体，速度快；不锁定语言",
    note = "SenseVoice 自带语种识别，不能强制输出语言。"
)
// 别忘了把 SENSEVOICE 加进 all = listOf(...)
```

**② `core/LangPolicy.kt`**：`enum ModelKind` 加成员（若沿用 QWEN 就跳过），并在 `langsFor/quickFor/lockSupported/effective` 的 `when` 里补分支。锁不了语言的模型统一 `effective()` 返回 `language = ""`。

**③ `asr/SherpaEngine.kt`**：`build()` 加分支，`transcribe()` 决定语言怎么给。

```kotlin
// build() 里
ModelKind.SENSE -> OfflineRecognizer.from_sense_voice(
    model = p("model.int8.onnx"),
    tokens = p("tokens.txt"),
    numThreads = threads,
    useItn = true,
    language = "",        // 空 = 自动
    provider = "cpu",
)
```
`ensure()` 的重建条件：如果语言是构建期参数（像 Canary），加
`val langChanged = target.kind == ModelKind.SENSE && this.language != language`。

**④ 测试**：`ModelSpecsTest` 加「必需文件齐全才算装好」；`LangPolicyTest` 加该模型的语言行为。

**⑤ 分发**：`scripts/push_models_to_phone.ps1` 的 `$catalog` 加一条（`id/label/dir/need`），这样 `-Models sense` 能推到手机。

**⑥ 验证**：装机 → 模型页「模型管理」→ 下载/推送 → 选「使用」→ 跑内置法语示例 → 看 `adb logcat` 有没有 `Load ... failed`。

---

## 配方 2：新增一个翻译引擎

**① `core/FreeTranslateParse.kt`**（引擎的枚举与文案都在这）

```kotlin
const val DEEPL_FREE = "deepl-free"
val ENGINE_IDS = listOf(GEMINI, GOOGLE, MYMEMORY, LOCAL_OPUS, LOCAL_NLLB, DEEPL_FREE)
fun label(id: String) = when (normalize(id)) { /* … */ DEEPL_FREE -> "DeepL（免费档）" else -> "Gemini 云端" }
fun hint(id: String)  = when (normalize(id)) { /* … */ DEEPL_FREE -> "免费额度少、需要 Key；走代理" else -> "" }
fun needsKey(id: String) = normalize(id) in setOf(GEMINI, DEEPL_FREE)
```

**② 网络实现**：照 `cloud/FreeTranslate.kt` 的写法（`HttpURLConnection` + `open(url, proxyUrl)` 的代理分支 + 超时 + 状态码归类），或直接在该文件里加一个 `private fun callDeepL(...)`。

**③ `MainActivity.translate()`**：在 `when (engine)` 里加分支，返回统一的 `GeminiClient.Result(ok, correctedSource, translation, error, ms, model, target, status)`，这样卡片渲染不用改。

**④ 测试**：`FreeTranslateParseTest` 加 id/label/hint/URL/解析断言（响应解析函数要能被纯字符串调用，别在里面发网络）。

---

## 配方 3：新增一个页面（例如「历史记录」）

1. 复制 `res/layout/page_params.xml` 改名为 `page_history.xml`，根 `LinearLayout` 的 id 设成 `pageHistory`，保留 `android:focusable="true" android:focusableInTouchMode="true"`。
2. `activity_main.xml` 的 `pageHost` 里加 `<include layout="@layout/page_history" android:visibility="gone"/>`。
3. `navBar` 复制一项 → id `navHistory`，图标 `ic_nav_history.xml`，label 用 `@string/tab_history`。
4. `strings.xml` 加 `tab_history`。
5. `MainActivity.initPages()` 的四个数组各加一项；`setPage()` 里 `listOf("转写","模型与输入","翻译","切句与参数")` 加标题。
6. `bindViews()` 里 `findViewById` 取新页控件。

> 导航栏是 `LinearLayout` 平铺，五项时每个 ~20% 宽；超过五项要改成可滚动或换 `BottomNavigationView`。

---

## 配方 4：改定稿卡片的信息

**只改样式**：`res/values/themes.xml` 里的字号/颜色 token，或在 `core/Ui.kt` 加辅助方法。
**改结构**：`MainActivity.renderFinal(line: FinalLine)`。

```kotlin
private fun renderFinal(line: FinalLine) {
    // 用 Ui.dp / Ui.textSize / Ui.color 取 token，不要写字面量
    // headRow：时间（12sp medium, text_soft）+ 「模型 · 语言」（11sp, text_dim）
    // body：15sp, lineSpacing 4dp
    // meta：「句长 2.5s · 796 ms · RTF 0.321」（11sp, text_dim）
    // 译文块：txWrap(bg_card_soft) + 「译文」10sp accent + 13sp 正文
    // 失败：「翻译失败」err 色 + 重试按钮(bg_btn_ghost)
}
```
验证：跑内置示例，确认原句、译文、重试三种状态都对；再 `export(srt=false)` 看导出文本没被结构改动影响。

---

## 配方 5：改 VAD / 草稿参数

1. `core/AsrSettings.kt`：加字段（默认值 + 类型），在 `sanitized()` 里钳制，在 `toJson/fromJson` 里补键。
2. `res/layout/page_params.xml`：加 `SeekBar` + 数值标签（标签样式 `RowLabel`，数值用 `Ui.labelValue`）。
3. `MainActivity`：`bindViews()` 取控件 → `bindSettings()` 里 `setOnSeekBarChangeListener` → 回调里 `settings = settings.copy(...).sanitized(); saveSettings(); applySettingsToUi()`。
4. `asr/Pipeline.kt`：如果参数影响切句（阈值/静音/最长），在 `accept()` 与 `tickPreview()` 里读 `settings`；影响 VAD 模型本身（阈值/最短语音）必须走 `makeVad()` 重建 → 在 `MainActivity.rebuildPipeline()` 里带上。

> 滑块拖动会高频触发：VAD 重建类的参数只在 `onStopTrackingTouch` 时应用，其余可以实时。

---

## 配方 6：换主题色 / 加暗色适配

1. 只改 `res/values/colors.xml`（亮色）与 `res/values-night/colors.xml`（暗色）里的**语义键**：`accent`、`accent_soft`、`accent_line`、`ok/warn/err` 及其 `_soft`。
2. 不要新增颜色键去「点缀」——`bg_*` drawable 已经按语义键取色，加键会出现只在某页生效的孤立色。
3. 改完必须两套都看：`adb shell cmd uimode night yes|no` 切换后截图。

---

## 配方 7：加一个单元测试（纯 JVM）

测试放在 `app/src/test/java/com/yg/frenchasr/core/`，只测 `core/` 里的东西（不碰 Android 框架，`Context` 相关的东西用接口或纯函数抽出来）。

```kotlin
class MyFeatureTest {
    @Test fun behaves() {
        assertEquals("expected", MyThing.doIt("input"))
    }
}
```
- 已有 `testOptions.unitTests.isReturnDefaultValues = true`，所以偶发的 `android.util.Log` 调用不会炸。
- 跑：`:app:testDebugUnitTest`；报告在 `app/build/test-results/testDebugUnitTest/*.xml`。
- 需要大文件的（分词器）把 fixture 放 `app/src/test/resources/`，用 `javaClass.classLoader.getResourceAsStream(...)` 读。

---

## 配方 8：改模型下载源 / 加镜像

`cloud/ModelManager.kt`：

```kotlin
private val BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
fun urlOf(spec: ModelSpec) = BASE + spec.dirNames.first().removeSuffix("/") + ".tar.bz2"
```
- 加镜像：给 `urlOf` 返回一个候选列表，`download()` 里按顺序 try，**保留 `.part` 语义**（同一 `.part` 只能对同一个 URL 有效，换源要换 `.part` 名或重新下）。
- 校验：现在没有 sha256。要加就在 `extract` 之前算摘要并与一张常量表比对——注意 tar 包体积大，别在主线程算。

---

## 附：常用 adb 片段

```powershell
$adb = "D:\Android\Sdk\platform-tools\adb.exe"
& $adb devices
& $adb install -r app\build\outputs\apk\debug\app-debug.apk
& $adb shell am force-stop com.yg.frenchasr
& $adb shell am start -n com.yg.frenchasr/.MainActivity
& $adb logcat -d -t 200 | Select-String "FATAL|sherpa-onnx|MT_LOAD|MODEL_READY"
& $adb shell screencap -p /sdcard/s.png; & $adb pull /sdcard/s.png shot.png; & $adb shell rm /sdcard/s.png
```
