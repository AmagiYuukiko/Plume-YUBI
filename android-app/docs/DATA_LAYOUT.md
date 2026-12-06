# 数据布局（DATA_LAYOUT）

## 1. 手机上的目录

App 的外部私有目录：`/sdcard/Android/data/com.yg.frenchasr/files/`（`Context.getExternalFilesDir(null)`）

```
files/
├── models/                          ← 模型根目录（等于 ModelManager.root）
│   ├── sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01/
│   ├── sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8/
│   ├── sherpa-onnx-whisper-turbo/
│   ├── sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/
│   └── onnx/                        ← 端侧翻译（OrtMt 用）
│       ├── opus-fr-en/
│       ├── opus-en-zh/
│       └── nllb-600m/
├── downloads/                       ← 下载中的 .tar.bz2 / .part
├── silero_vad.onnx                  ← 首次启动从 assets 复制出来（Vad 需要真实路径）
├── autotest.flag                    ← 存在即启用 autotest
├── autotest.txt                     ← autotest 日志
└── profileInstalled                 ← 一次性标记（历史遗留）

shared_prefs/french_asr.xml          ← 见下
```

## 2. 每个模型目录里需要什么

| 模型 | 目录 | 必需文件 |
|---|---|---|
| Cohere 2B | `sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01` | `encoder.int8.onnx`、`encoder.int8.onnx.data`、`decoder.int8.onnx`、`tokens.txt` |
| Canary 180M | `sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8` | `encoder.int8.onnx`、`decoder.int8.onnx`、`tokens.txt` |
| Whisper Turbo | `sherpa-onnx-whisper-turbo` | `turbo-encoder.int8.onnx`、`turbo-decoder.int8.onnx`、`turbo-tokens.txt` |
| Qwen3-ASR | `sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25`（或 `…-1.7B-int8`） | `conv_frontend.onnx`、`encoder.int8.onnx`、`decoder.int8.onnx`、`tokenizer/`（目录） |

> 判定「已安装」= `ModelSpec.resolve()` 扫到某个 `dirNames` 候选里**必需文件（与目录）全都存在**。多一个 `test_wavs/` 不影响。

## 3. 端侧翻译目录（`models/onnx/`）

### `opus-fr-en/` 与 `opus-en-zh/`

| 文件 | 用途 |
|---|---|
| `encoder.int8.onnx` / `decoder.int8.onnx` | 推理主体（decoder 无 KV-cache） |
| `spm_source.json` / `spm_target.json` | sentencepiece 词表 + **`v`（vocab id）** + `pad`（decoder_start） |
| `mt_meta.json` | `{ "decoder_start_token_id": 59513 }`（en-zh 是 65000） |

### `nllb-600m/`

| 文件 | 用途 |
|---|---|
| `encoder.int8.onnx`（399 MB）/ `decoder.int8.onnx`（698 MB） | 推理主体 |
| `nllb_vocab.txt` | 每行 `id\tpiece`（256,204 行） |
| `nllb_merges.txt` | BPE 合并表（514,098 行） |
| `nllb_meta.txt` | `unk=3 bos=0 eos=2 pad=1 add_prefix_space=True special_count=207` |
| `mt_meta.json` | `decoder_start_token_id: 2`（= `</s>`） |

> 这些文件由仓库根目录的 `scripts/export_onnx_mt.py`、`export_spm_json.py`、`export_nllb_tokenizer.py` 生成；手机上不需要 `tokenizer.json`（30 MB）之类的大件。

## 4. SharedPreferences：`french_asr.xml`

- `settings_json`：整个 `AsrSettings` 的 JSON（MiniJson 序列化）
- `gemini_api_key`：明文 API Key（**没有加密**，见 README「已知限制」）
- `cloud_translate_consented`：bool，默认 `false`。「是否看过并同意把转写文本发到云端服务商」，
  与 Engine 选择解耦；清 Key / 换引擎都不会自动重置。删掉这一项等于让用户下次开云端翻译时重新确认。

`settings_json` 的键与默认值：

| 键 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `modelId` | string | `cohere-2b` | `cohere-2b` / `canary-180m` / `whisper-turbo` / `qwen3-asr` |
| `threads` | int | 4 | 吸附到 1/2/4/6/8 |
| `rollingPreview` | bool | true | 边说边刷草稿 |
| `previewIntervalMs` | int | 500 | 草稿间隔（页面上 300–2000） |
| `minPreviewSec` | double | 0.5 | 缓冲低于此不推理 |
| `vadThreshold` | double | 0.5 | Silero 阈值 |
| `vadMinSilence` | double | 0.4 | 判停时长（秒） |
| `vadMinSpeech` | double | 0.25 | 最短语音 |
| `vadMaxSpeech` | double | 15 | 最长语音（强制切段） |
| `languageLock` | bool | true | 「限制模型推理输出语言」开关 |
| `language` | string | `fr` | Cohere 支持 14 语；Canary 只 fr/en/es/de；Qwen 忽略 |
| `prompt` | string | `""` | 对话提示词（术语/场景/说话人） |
| `autoTranslate` | bool | **false** | 定稿后自动翻译；默认关，保持「纯离线」口径（云端引擎开启时会弹一次隐私确认） |
| `targetLang` | string | `zh` | zh/en/fr/ja/ko/de/es |
| `geminiModel` | string | `gemini-2.5-flash` | Gemini 模型 id |
| `translateEngine` | string | `gemini` | `gemini` / `google-free` / `mymemory` / `local-opus` / `local-nllb` |
| `contextSentences` | int | 4 | 给 Gemini 的前文句数（0–10） |
| `proxyUrl` | string | `""` | 空 = 走系统代理/直连 |

**改 prefs 的正确姿势**（否则会被 App 的 onPause 覆盖）：

```powershell
& $adb shell am force-stop com.yg.frenchasr
# 写 /data/local/tmp/fw.xml（注意 JSON 里的双引号要写成 &quot;）
& $adb push fw.xml /data/local/tmp/fw.xml
& $adb shell "run-as com.yg.frenchasr cp /data/local/tmp/fw.xml shared_prefs/french_asr.xml"
& $adb shell am start -n com.yg.frenchasr/.MainActivity
```

一份可用的最小 XML：

```xml
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="settings_json">{&quot;modelId&quot;:&quot;cohere-2b&quot;,&quot;threads&quot;:4,&quot;language&quot;:&quot;fr&quot;,&quot;languageLock&quot;:true,&quot;autoTranslate&quot;:false,&quot;translateEngine&quot;:&quot;local-nllb&quot;}</string>
</map>
```

> 没写的键会取 `AsrSettings` 的默认值——**这等于把用户改过的参数重置**。要保留就把所有键都写全。

## 5. 导出与分享

- 导出 TXT / SRT 走 `FileProvider`（authority `${applicationId}.fileprovider`，路径见 `res/xml/file_paths.xml`）：文件写在 `files/` 或 `cache/`，然后 `share` 出去。
- 双语导出 = 原文行 + 译文行（`SrtExport.toTxt/toSrt(lines, bilingual = true)`）。

## 6. 桌面端（`parakeet-fr-workbench/`，非 App）

同一个仓库根目录还有一套 FastAPI 桌面工作台（`app/`、`scripts/`、`models/`），是这些模型/权重的来源与实验场：模型下载、ONNX 导出、分词器导出、对照跑分都在那里。**它不参与 APK 构建**，但重新导出模型/词表时必须用它。

| 路径 | 用途 |
|---|---|
| `models/` | 原始模型（sherpa 目录 + `nllb-600m-fp32/` + `onnx/` 导出产物） |
| `scripts/export_onnx_mt.py` | PyTorch → ONNX（encoder/decoder 分离、int8 动态量化） |
| `scripts/export_spm_json.py` | sentencepiece → `spm_*.json`（带 `v` 与 `pad`） |
| `scripts/export_nllb_tokenizer.py` | NLLB tokenizer → `nllb_vocab.txt` / `nllb_merges.txt` / `nllb_meta.txt` |
| `scripts/gen_tokenizer_fixtures.py` | 生成单测对拍基准 |
| `scripts/push_models_to_phone.ps1` | 把模型/词表推到手机（`-Models canary,cohere`、`-LocalEngines`） |
| `scripts/phone_mt_autotest.ps1` | 真机端侧翻译跑分（改 prefs + 触发 autotest + 打印结果） |
