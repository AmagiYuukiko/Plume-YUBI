# 踩坑记录（PITFALLS）

> 每一条都是真实踩过的，按「症状 → 根因 → 修法」写。**改代码前扫一遍，能省几个小时。**

## 1. 装好模型，App 一启动就静默退出，没有 Java 异常

- **症状**：点图标闪一下就没了；`adb logcat` 只有两行：
  ```
  W sherpa-onnx: You are using an absolute path '/.../tokens.txt', but assetManager is NOT set to null
  F sherpa-onnx: Read binary file: Load '/.../tokens.txt' failed
  ```
  `dumpsys activity exit-info` 显示 `reason=1 (EXIT_SELF) status=255`。
- **根因**：`OfflineRecognizer(assets, cfg)` / `Vad(assets, cfg)` 的第一个参数传了非 null 的 `AssetManager`。模型在外部存储用绝对路径时，sherpa 会因为「有 assetManager」而走 asset 分支。
- **修法**：一律 `OfflineRecognizer(null, cfg)`、`Vad(null, cfg)`。见 `asr/SherpaEngine.kt`。

## 2. `Can only use lower 16 bits for requestCode`

- **症状**：`registerForActivityResult` 抛 `IllegalArgumentException`。
- **根因**：appcompat 1.2.0 自带的 fragment 1.1.0 用高位塞 requestCode，与 `androidx.activity` 新版冲突（本项目为了体积没升 appcompat）。
- **修法**：不用 `registerForActivityResult`，改旧式 `ActivityCompat.requestPermissions` + `startActivityForResult` + `onActivityResult`，常量 `REQ_MIC=2001 / REQ_NOTIFY=2002 / REQ_FILE=2010 / REQ_PROJ=2011`。**这也是不用 Fragment / ViewPager 的原因之一。**

## 3. VAD 灯会亮，但永远没有定稿

- **症状**：`isSpeechDetected()` 为真、电平条在动，但 `onFinal` 从不触发；打印段长度是 0。
- **根因**：`VoiceActivityDetector.pop()` 会**释放**该段的 PCM 缓冲。先 `pop()` 再读 `front().samples` 只能拿到空数组。
- **修法**：
  ```kotlin
  val seg = vad.front
  val samples = FloatArray(seg.samples.size).also { seg.samples.copyInto(it) }  // 先复制
  vad.pop()                                                                    // 再释放
  ```
  见 `asr/Pipeline.kt` 的 `drainSegments()`。

## 4. 端侧翻译整段乱码：`喜,欢迎 来到这本笔录 研讨会。`

- **症状**：OPUS 两段链路输出像是「另一个语言的同音字」，`fr→en` 段就已经错。
- **根因**：Marian 的 `source.spm`（32000 pieces）piece 下标与 `vocab.json`（59514 项）的 id **是两套空间**——32000 个位置里只有 2 个相同。`▁Bonjour` 的 sp 下标是 4252，而模型 embedding 里是 **8703**。
- **修法**：导出 `spm_*.json` 时给每个 piece 带 `v`（vocab id），`SpmUnigram.encode` 输出 `v`、`decode` 用 `v→piece` 反查表。校验：`Bonjour et bienvenue…` 的编码必须是 `[8703, 11, 15738, 31, 497, 8567, 5, 27597, 3, 0]`。

## 5. ONNX 翻译一直复读到上限：`音质仍然清晰而自然。 。 。 。 。`

- **根因**：导出的 decoder 没有 KV-cache，每步整段重算，与 HuggingFace `generate` 的增量路径在浮点上不一致（该模型 top1/top2 差距只有 0.01）。一旦走偏就进复读，或者吐出训练数据里混入的 ASS 字幕标签 `{\fn黑体...}`。
- **修法**：保留三条硬约束——① 最近 8 token 重复惩罚 ÷1.15；② 输出 >4 token 且以 `。./？?！!` 结尾立即停；③ 出现 `{` 立即截断；最后用 `\{[^{}]*\}` 清洗。beam search 试过，更慢也更差（38 char/s vs 110），不要用。

## 6. NLLB 只翻半句就结束

- **症状**：`Le dossier d'AMM a été déposé en mars, et nous surveillons un effet indésirable rare.` → `据说,AMM病例于3月份提交`（后半句没了）。greedy / beam / 不同重复惩罚都一样，PyTorch 原生 `generate` 同样。
- **根因**：不是量化、不是导出，是 NLLB-600M 的 greedy 在该句上「自认为说完」。
- **修法**：**按逗号分句**（`splitClauses`）逐段翻译再拼接。整句进、句子级出，就不会提前 EOS。

## 7. `2 files found with path 'lib/arm64-v8a/libonnxruntime.so'`

- **根因**：`sherpa-onnx-2.0.3.aar` 自带 `libonnxruntime.so`（1.28.2，静态链接、strip，**不导出 `OrtGetApiBase`**），`onnxruntime-android` AAR 也带一份。
- **修法（当前方案）**：不走 Maven 的 `onnxruntime-android`，改成本地 `libs/onnxruntime-java-1.32.0.jar`（Java 绑定）+ `jniLibs/arm64-v8a/libonnxrt_arm2.so`（ORT 1.32 的 `.so`，ELF 里 `DT_SONAME` 与 `libonnxruntime4j_jni.so` 的 `DT_NEEDED` 都改成了 `libonnxrt_arm2.so`）。改名工具：`scripts/patch_ort_so.py`（等长替换）。
- **踩过的坑**：只拷 `classes.jar` 不拷 `libonnxruntime4j_jni.so` → `UnsatisfiedLinkError: library "/system/lib64/libonnxruntime4j_jni.so" ... not accessible`；直接复用 sherpa 的 `libonnxruntime.so` → `cannot locate symbol "OrtGetApiBase"`。

## 8. `Source.spm` 的 `pad_id()` 是 -1

- **症状**：Marian decoder 起始 token 用了 -1 / 0，输出全是垃圾或直接崩。
- **根因**：sentencepiece 的 `pad_id()` 常是 -1（没有显式 pad），真正的 `decoder_start_token_id` 在 `config.json`（`opus-mt-fr-en` = 59513，`opus-mt-en-zh` = 65000）。
- **修法**：导出时从 `config.json` 读，写进 `spm_*.json` 的 `pad`；NLLB 的 `decoder_start_token_id` 是 **2（`</s>`）**，不是 pad(1)。

## 9. 换模型后 UI 显示「已就绪」，但其实没加载

- **根因**：`apply_config`/`reloadModel` 会乐观地把状态置成 `loading`，如果 `ensure()` 判定「模型与线程都没变」直接 return，状态就永远停在 `loading`；反过来若 UI 只按 `ready` 布尔判断，会显示旧的「已就绪」。
- **修法**：`ensure()` 的同形状分支必须显式 `modelState = READY`；UI 的 `updateModelCard()` 每次都要重算文案，不要缓存。

## 10. 用 adb 改 SharedPreferences 后被覆盖回去

- **症状**：`run-as … cp prefs.xml` 之后重启 App，设置又变回去了。
- **根因**：App `onPause` 会用自己的内存态重写 prefs。
- **修法**：**先 `am force-stop`，再写 prefs，再 `am start`**。顺序反了必被覆盖。

## 11. 手机端模型目录「被嵌套」了

- **症状**：`models/models/…`，App 显示未安装。
- **根因**：App 启动时会 `mkdirs()` 建 `models/`，此时再 `mv models_bak models` 就会把目录塞进去。
- **修法**：`mv models/models_bak/* models/ && rmdir models/models_bak`；以后搬目录用内容级移动，不要整目录改名。

## 12. 空 Loopback 端点抓不到数据

- **症状**：选了「系统内录」，电平一直是 0。
- **根因**：Windows/Android 的 Loopback 端点在没有播放时**不产生音频包**。
- **修法**：先放点声音再抓（桌面端用 `ffplay` 播放样本验证过）；手机端 `PlaybackCapture` 5 秒无数据会提示「可能不允许被内录」。

## 13. 桌面端 PowerShell 改文件把中文写坏

- **坑**：`Get-Content`/`Set-Content` 在中文 Windows 上按 cp936 处理 UTF-8；`Set-Content -Encoding UTF8` 会写 BOM 让 Kotlin/PS 解析失败。
- **修法**：改文本用编辑器/`write` 工具，或 `[System.IO.File]::ReadAllText/WriteAllText` + `UTF8Encoding($false)`；`.ps1` 脚本必须 **UTF-8 with BOM**，改完用 `[System.Management.Automation.Language.Parser]::ParseFile` 校验。

## 14. `adb exec-out screencap -p > x.png` 得到损坏文件

- **修法**：`adb shell screencap -p /sdcard/s.png` → `adb pull` → `adb shell rm`。PowerShell 里重定向会把二进制搞坏。

## 15. 改了图标/名字，手机上还是旧的

- **根因**：`com.android.settings` 与 launcher 会缓存 `ResolveInfo` 的 label/icon。
- **修法**：`am force-stop com.android.settings` + 重启 launcher；彻底刷新要卸载重装（会清数据）或重启设备。

## 16. 页面切回来停在中段

- **根因**：隐藏页里的 `EditText` 抢焦点，`ScrollView` 自动滚到它。
- **修法**：每个页面根 `LinearLayout` 加 `focusable="true"` + `focusableInTouchMode="true"`；`setPage()` 里对目标页 `ScrollView` 调 `scrollTo(0,0)`。

## 17. 按钮文字换行成两行

- **根因**：40/46 dp 高度 + 12–13sp 文字 + 4 个字，宽度一挤就折行。
- **修法**：`BtnSeg/BtnSegPrimary` 样式统一 `singleLine=true` + `paddingHorizontal 8dp`；线程 chip 用数字（`1/2/4/6/8`），语言 chip 用 `label(code)` 不要 `label (code)` 双写。

## 18. `Get-Content` 读 XML 里的中文是乱码

- 只是显示问题，文件没坏。判断文件好坏用 `XmlDocument.Load` 或直接 build；不要在乱码的观感上「修文件」。
