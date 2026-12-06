# 架构（ARCHITECTURE）

## 1. 三层，一条数据流

```
┌──────────────── 采集层（audio/） ────────────────┐
│ MicCapture        AudioRecord 16 kHz mono        │
│ FileStreamer      MediaExtractor+MediaCodec → 16k│
│ PlaybackCapture   AudioPlaybackCapture (API 29+) │
└───────────────────────┬──────────────────────────┘
                        │ ShortArray（PCM16 单声道 16k）
                        ▼
┌────────────── 管道层（asr/Pipeline） ─────────────┐
│ accept(pcm) → VAD.acceptWaveform                 │
│   说话中：把帧累加进 buffer、回调 onLevel          │
│   VAD 切出整段：front().samples → 交 worker 定稿   │
│ 预览调度器：每 previewIntervalMs 用当前 buffer 出草稿│
└───────────────────────┬──────────────────────────┘
                        │ FloatArray（-1..1, 16k）
                        ▼
┌──────────── 推理层（asr/SherpaEngine） ───────────┐
│ OfflineRecognizer（四选一，按 ModelSpec 构建）      │
│ transcribe(samples) → (text, ms)                  │
└───────────────────────┬──────────────────────────┘
                        │ 文本
                        ▼
┌──────────── 展示与翻译（MainActivity + cloud/） ───┐
│ renderFinal() 生成定稿卡 → 需要翻译时：             │
│   local-nllb / local-opus → cloud/OrtMt（ONNX）    │
│   gemini → cloud/GeminiClient（REST）             │
│   google-free / mymemory → cloud/FreeTranslate    │
└───────────────────────────────────────────────────┘
```

关键点：**采集线程永不阻塞**。所有 VAD 之外的计算（草稿、定稿、翻译）都进队列。

## 2. 线程模型

| 线程 / 执行器 | 谁创建 | 干什么 | 注意 |
|---|---|---|---|
| 主线程 | Android | UI、`renderFinal`、`setState` | 任何 >16 ms 的活儿都不许放这里 |
| 采集线程 | `MicCapture` / `FileStreamer` / `PlaybackCapture` 各自 | 读 PCM，回调 `Pipeline.accept` | 回调里只做 `FloatArray` 转换 + VAD |
| `asr-worker` | `Pipeline.start()` 里的 `Executors.newSingleThreadExecutor` | 定稿推理（`transcribe`） | 单线程串行，`finalBusy` 防堆积 |
| `asr-preview` | `Pipeline.start()` 里的 `newSingleThreadScheduledExecutor` | 每 `previewIntervalMs` 触发草稿 | 与 worker 抢模型，靠 `previewBusy` 让路 |
| `model-load` | `MainActivity.reloadModel` 起的 `Thread` | `engine.ensure(...)`（加载/重建） | 加载期间 `model_state=loading`，UI 只读状态 |
| Dispatchers.IO | `MainActivity.translate` 的 `withContext` | ONNX 翻译 / HTTP | 结果回调主线程更新卡片 |
| `translation` 协程 | 每条定稿一个 `CoroutineScope` job | 独立翻译，可取消 | 清空列表时统一取消 |

## 3. 状态归属

| 状态 | 唯一属主 | 落盘处 | 谁读 |
|---|---|---|---|
| 全部可调参数（模型/线程/语言锁/提示词/翻译引擎…） | `AsrSettings`（不可变 data class） | `SharedPreferences("french_asr").settings_json`（MiniJson 序列化） | `MainActivity.settings` 字段、`Pipeline`、`SherpaEngine.ensure` |
| 已加载的 recognizer + VAD | `SherpaEngine` | 内存 | `Pipeline` |
| 定稿列表 | `MainActivity.finals: MutableList<FinalLine>` | 内存（不落盘） | 渲染 / 导出 / 复制 |
| 端侧翻译会话 | `OrtMt`（`OrtSession` + 分词器） | 内存 | `MainActivity.translate` |
| API Key | `Prefs` | `SharedPreferences("french_asr").gemini_api_key` | `GeminiClient` / `FreeTranslate` |
| 模型安装状态 | `ModelManager`（从磁盘扫描） | `files/models/` 目录本身 | 模型页、对话框 |

**改设置的唯一入口**是 `MainActivity.saveSettings()`：它写 prefs → 更新 `Pipeline.settings`（新建实例，`Pipeline` 每次读最新引用）→ 需要时 `reloadModel()`。不要在别处直接写 prefs。

## 4. 一条定稿的生命周期

1. `Pipeline.accept(pcm)`：`Dsp.pcm16ToFloat` → `vad.acceptWaveform`。
2. `vad.isSpeechDetected()` 为真 → 帧累加进 `buffer`；同时算 RMS 回调 `onLevel(level, speaking)` 驱动电平条与 VAD 圆点。
3. `vad.empty()` 为假 → `seg = vad.front`，**先复制 `seg.samples`，再 `vad.pop()`**（`pop()` 会释放缓冲，顺序错就永远拿到空数组——见 PITFALLS #3）。
4. 复制出的整段 `submitFinal`：worker 里 `engine.transcribe(samples)` → `listener.onFinal(text, startSec, endSec, ms)`。
5. `MainActivity.renderFinal` 生成卡片：时间、模型短名 · 语言、正文、`句长 X s · ms · RTF`。
6. `settings.autoTranslate` 为真 → `translate(line, tx, retry)`：本地引擎走 `OrtMt`，云端走 HTTP；成功填入译文块，失败显示重试按钮。

草稿是另一条路：`asr-preview` 每 `previewIntervalMs` 检查「说话中 + 缓冲 ≥ minPreviewSec + 无正在进行的推理」，就把当前 buffer 整体转写一次，回调 `onDraft` 写进草稿框——**草稿不写 final 列表，也不翻译**。

## 5. 切模型 / 切语言 / 切线程

```
用户操作 → settings = settings.copy(...).sanitized() → saveSettings()
        → updateModelCard()（立即改 UI，显示 loading）
        → reloadModel()（后台线程）
              → SherpaEngine.ensure(modelId, modelsRoot, threads, language, hotwords, null)
                    sameModel && sameThreads && !langChanged ?
                        → 只更新 language / hotwords 字段（Cohere/Whisper 语言与 Qwen 热词均走 per-stream，瞬时）
                        → 返回 true
                    否则：release() → System.gc() → build() → 新的 recognizer
              → 回调主线程：setState("已就绪"/"失败")、rebuildPipeline()
```

- Qwen 热词走 per-stream `stream.setOption("hotwords", ...)`，构建期置空，改提示词即时生效、不重建。
- `langChanged` 只对 Canary 有意义（`srcLang`/`tgtLang` 也是构建期参数）。
- 线程数变化一定重建（`numThreads` 在构建期定死）。
- 重建期间 `Pipeline` 仍在收音频：`transcribe` 发现 `recognizer == null` 会返回空串并跳过定稿（不崩、不写脏数据）。

## 6. 页面结构

单 Activity，四个页面是四个独立 XML（`page_transcribe` / `page_models` / `page_lang` / `page_params`），通过 `<include>` 塞进 `activity_main.xml` 的 `pageHost`（`FrameLayout`），底部 `navBar` 四项切换 `visibility`。

- 为什么不用 Fragment：早期 appcompat 1.2.0 带的 fragment 1.1.0 曾让 `registerForActivityResult` 抛 `Can only use lower 16 bits for requestCode`，且 Fragment 重建会打断进行中的识别。单 Activity + visibility 切换让引擎与 `Pipeline` 天然不重建。
- 页内滚动容器都是 `ScrollView`；`setPage()` 会 `scrollTo(0,0)`，避免停在上一页的位置。根容器带 `focusable=true`，防止隐藏页里的 `EditText` 抢焦点导致列表跳位。

## 7. 端侧翻译（cloud/OrtMt）

- 两张网：`OPUS` = OPUS-MT fr→en + en→zh 两段级联；`NLLB` = NLLB-200-distilled-600M 单跳 fr→zh。
- 都是 encoder/decoder 分离导出的 ONNX int8，**没有 KV-cache**：每步把整段 `decoder_input_ids` 重新喂一遍（句子级 <64 token 可接受）。
- 输入侧：OPUS 用 `SpmUnigram`（sentencepiece 词表 + `v` 字段做 id 映射）；NLLB 用 `NllbBpe`（256k 词表 + 514k merges 的 BPE）。
- 输出侧统一 `runStage` 解码：重复惩罚 → 目标 EOS 判停 → 标点早停 → `{` 截断 → 正则清洗残留 `{...}`。
- 必须先 `splitClauses(text)`（按 `,;:，；：` 切，短于 12 字符并入下一段），否则 NLLB 会在第一个逗号处「自认为说完」提前吐 EOS，后半句直接丢。

## 8. 模型下载（cloud/ModelManager）

- 源：`https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/<dirName>.tar.bz2`。
- 流程：`HttpURLConnection` + `Range: bytes=<已有> -` 写入 `downloads/<id>.tar.bz2.part` → 206 续传、416 视为完成 → `TarBz2.extract`（`BZip2CompressorInputStream` + `TarArchiveInputStream`，剥掉顶层目录）→ 落到 `files/models/<dirName>/`。
- `Job` 包一个守护线程 + `AtomicBoolean cancelled`，取消即停，`.part` 保留（下次接着下）。
- 状态由磁盘决定（`ModelSpec.resolve` 检查必需文件是否齐全），所以「删掉目录」等于「卸载模型」。
