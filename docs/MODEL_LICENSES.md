# 模型与第三方组件许可（MODEL LICENSES）

> 语笔 / Plume 本身是 [Apache-2.0](../LICENSE)，但**模型权重不在本仓库内**，各自归上游发布方管。
> 这一页把「用了谁的东西、什么许可、能不能商用」一条条落表，避免上线前才发现某个权重是非商用。
>
> 整理日期：2026-12-06。许可条款会变（尤其 gated 模型），**每次发版前请按本页最后一节复核一次**。
> 凡本仓库离线无法确认的字段，一律显式写「商用前需核对上游 HuggingFace 模型卡」，不猜、不填空。

## 0. 一页结论（给赶时间的人）

| 用途 | 组件 | 许可 | 商用 | 一句话 |
|---|---|---|---|---|
| 运行时 | sherpa-onnx 2.0.3 | Apache-2.0 | ✅ | 随便用，保留声明 |
| 运行时 | ONNX Runtime 1.32 | MIT | ✅ | 随便用，保留声明 |
| VAD | Silero VAD | MIT | ✅ | 直接随包分发 |
| 解压（仅构建/运行依赖） | Apache Commons Compress | Apache-2.0 | ✅ | 只解 `.tar.bz2` |
| ASR | Cohere Transcribe 2B | Apache-2.0（HF 上为 gated） | ✅（需接受条款） | 商用可以，但分发权重前重读条款 |
| ASR | Whisper Large-v3-Turbo | MIT（父模型 Whisper large-v3 为 Apache-2.0） | ✅ | 商用最省心的一档 |
| ASR | Qwen3-ASR | Apache-2.0 | ✅ | 商用可以，保留声明 |
| ASR | NVIDIA Canary 180M Flash | CC BY 4.0 | ✅（需署名） | 必须给 NVIDIA 署名 |
| MT | NLLB-200 distilled 600M | **CC BY-NC 4.0** | ❌ **不可商用** | 产品商业化必须换模型或另谈授权 |
| MT | OPUS-MT（Helsinki-NLP，fr→en / en→zh） | CC BY 4.0 | ✅（需署名） | 需给 Helsinki-NLP 署名 |

**最要紧的一条：NLLB-200 是 CC BY-NC 4.0（非商用）。** 只要 App 以商业方式分发（含预装、SaaS、付费下载），
就不能带 NLLB 权重；纯离线卖点若只保留 OPUS-MT + Canary/Whisper，商用链路是干净的（记得署名）。

## 1. 运行时与基础库（随 APK 分发）

| 组件 | 版本 / 形态 | 上游 | 许可 | 商用注意 |
|---|---|---|---|---|
| sherpa-onnx | `app/libs/sherpa-onnx-2.0.3.aar`（自带 `libonnxruntime.so`） | [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) | Apache-2.0 | 保留 LICENSE / NOTICE；AAR 内的第三方声明随包带上 |
| ONNX Runtime | `app/libs/onnxruntime-java-1.32.0.jar` + `jniLibs/arm64-v8a/libonnxrt_arm2.so` | [microsoft/onnxruntime](https://github.com/microsoft/onnxruntime) | MIT | `.so` 改过 SONAME（见 `scripts/patch_ort_so.py`），属再分发，保留 MIT 声明 |
| Silero VAD | `assets/silero_vad.onnx` | [snakers4/silero-vad](https://github.com/snakers4/silero-vad) | MIT | MIT 允许随包分发；如换自训练版本需重新核对 |
| Apache Commons Compress | Gradle 依赖 1.21 | [apache/commons-compress](https://commons.apache.org/proper/commons-compress/) | Apache-2.0 | 仅用于解压模型包 |
| Kotlin / AndroidX | Gradle 依赖 | JetBrains / Google | Apache-2.0 | 常规声明即可 |

> `AGENTS.md` / `README.md` 里「第三方与许可」表与本表是同一份事实，改一处记得同步另一处。

## 2. ASR 模型（4 个，均不进 APK，用户下载或 adb push）

四个模型都由用户自己下到 `Android/data/com.yg.frenchasr/files/models/`，App 不代为分发，
但**产品一旦预装或托管权重，分发行为就落到了你头上**，下面「商用注意」按最严口径写。

### 2.1 Cohere Transcribe 2B（`cohere-2b`）

- **上游**：Cohere / CohereLabs 在 HuggingFace 发布 `CohereLabs/cohere-transcribe-03-2026`（2B，Conformer encoder-decoder，14 语种），
  sherpa-onnx 侧由 `csukuangfj2/sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01` 导出为 ONNX int8。
- **许可**：**Apache-2.0**。该模型在 HuggingFace 上是 **gated**（要先在模型页接受许可条款才能下载）。
- **商用注意**：
  - Apache-2.0 允许商用与再分发，但必须保留版权与许可声明、标注修改（INT8 量化属修改）。
  - 权重下载需要 HF 账号接受条款；**若把权重直接塞进 APK 或自家 CDN 分发，先重读当时生效的条款**（gated 模型条款可能单独更新）。
  - 出处：[CohereLabs/cohere-transcribe-03-2026](https://huggingface.co/CohereLabs/cohere-transcribe-03-2026)、
    [sherpa-onnx ONNX 导出](https://huggingface.co/csukuangfj2/sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01)、
    [sherpa 文档](https://github.com/k2-fsa/sherpa/blob/master/docs/source/onnx/cohere_transcribe/pretrained.rst)。

### 2.2 Whisper Large-v3-Turbo（`whisper-turbo`）

- **上游**：OpenAI `openai/whisper-large-v3-turbo`（large-v3 的剪枝+微调版），sherpa-onnx 导出目录 `sherpa-onnx-whisper-turbo`。
- **许可**：模型卡标 **MIT**；其父模型 `openai/whisper-large-v3` 标 **Apache-2.0**（两份条款都在，MIT 更宽松且兼容）。
- **商用注意**：
  - 商用最省心的一档：MIT/Apache-2.0 都允许商用、修改、再分发，保留声明即可。
  - 若法务要求「单一许可」，按 **Apache-2.0** 处理（更严的那份）最稳。
  - 出处：[openai/whisper-large-v3-turbo](https://huggingface.co/openai/whisper-large-v3-turbo)。
  - 已知许可口径讨论（MIT vs Apache-2.0）：[模型卡 discussion #73](https://huggingface.co/openai/whisper-large-v3-turbo/discussions/73)。

### 2.3 Qwen3-ASR 0.6B / 1.7B（`qwen3-asr`）

- **上游**：阿里云 Qwen 团队（HuggingFace `Qwen/` 系列），sherpa-onnx 导出 `sherpa-onnx-qwen3-asr-*-int8`。
- **许可**：**Apache-2.0**（Qwen3-ASR 权重由其发布方以 Apache-2.0 提供，社区 MLX / ONNX 转换沿用同许可）。
- **商用注意**：
  - Apache-2.0 → 可商用，保留声明 + 标注修改（量化/转换）。
  - 该子型号较新，**商用前需核对上游 HuggingFace 模型卡**（确认具体 checkpoint 的 license 字段与是否有额外使用政策）。
  - 出处：[Qwen 组织](https://huggingface.co/Qwen)、[qwen3-asr 转换说明（Apache-2.0）](https://pypi.org/project/qwen3-asr-mlx/)。

### 2.4 NVIDIA Canary 180M Flash（`canary-180m`）

- **上游**：NVIDIA `nvidia/canary-180m-flash`（NeMo Canary 系列，en/es/de/fr 四语），sherpa-onnx 导出 `sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8`。
- **许可**：**CC BY 4.0**（Creative Commons Attribution 4.0）。
- **商用注意**：
  - **可以商用**，但必须**署名 NVIDIA**（App 的「关于 / 第三方许可」页要能看到出处与许可链接），并标明是否修改（INT8 量化）。
  - CC BY 不提供专利授权，也不含商标授权；不要用 NVIDIA / Canary 名义做背书宣传。
  - 出处：[nvidia/canary-180m-flash](https://huggingface.co/nvidia/canary-180m-flash)、
    [CC BY 4.0 全文](https://creativecommons.org/licenses/by/4.0/legalcode)。

## 3. 端侧翻译模型（2 个，不进 APK）

### 3.1 NLLB-200 distilled 600M（`local-nllb`）

- **上游**：Meta AI `facebook/nllb-200-distilled-600M`，本项目用 ONNX int8 单跳 fr→zh。
- **许可**：**CC BY-NC 4.0（非商用）**。
- **商用注意**：
  - **不可商用**。任何商业分发（预装、付费、随硬件出货、对外 SaaS）都不能带这份权重。
  - 内部评估、研究、个人使用可以；商用需要**另行向 Meta 取得商业授权**，或换成许可干净的模型
    （例如 OPUS-MT 链路、或自训/购买授权的 MT 模型）。
  - 因为这条，App 里 NLLB 只能作为「用户自己下载的可选引擎」，**发布包与自家下载源都不要托管 NLLB 权重**。
  - 出处：[facebook/nllb-200-distilled-600M](https://huggingface.co/facebook/nllb-200-distilled-600M)（license: `cc-by-nc-4.0`）。

### 3.2 OPUS-MT（`local-opus`）

- **上游**：Helsinki-NLP `Helsinki-NLP/opus-mt-fr-en` 与 `Helsinki-NLP/opus-mt-en-zh`（Marian / OPUS-MT），本项目导出为 ONNX int8 两段级联。
- **许可**：**CC BY 4.0**。
- **商用注意**：
  - **可以商用**，需署名 **Helsinki-NLP / OPUS-MT** 并给出许可链接；标明量化/导出等修改。
  - 训练数据来自 OPUS 语料，各语料自身条款不同；Helsinki-NLP 以 CC BY 4.0 发布模型，**商用前建议再核对该具体语言对模型卡的 license 字段**（个别语言对标注可能不同）。
  - 出处：[Helsinki-NLP/Opus-MT](https://github.com/Helsinki-NLP/Opus-MT)、
    [Helsinki-NLP/opus-mt-fr-en](https://huggingface.co/Helsinki-NLP/opus-mt-fr-en)、
    [Helsinki-NLP/opus-mt-en-zh](https://huggingface.co/Helsinki-NLP/opus-mt-en-zh)。

## 4. 云端翻译（不涉及权重分发，但涉及数据出境）

| 通道 | 端点 | 条款要点 |
|---|---|---|
| Gemini | `generativelanguage.googleapis.com` | 受 Google API 服务条款与生成式 AI 附加条款约束；**开启前必须让用户明确同意把转写文本发出去**（App 内 `prefs.cloudTranslateConsented` 记录这一次同意） |
| Google 网页翻译（免 Key） | `translate.googleapis.com/translate_a/single` | 非公开 API，随时可能变或限流；商用前核对 Google 条款，不建议作为付费功能唯一依赖 |
| MyMemory | `api.mymemory.translated.net` | 匿名有每日字符配额，条款见其站点；商用需自行确认 |

App 的隐私口径：**音频永不上传**，云端翻译只发文字；用户可在「翻译」页把引擎切到本地 OPUS / NLLB 全程离线。
`autoTranslate` 默认 `false`，即默认不发任何文字出去。

## 5. 发版前的复核清单（每次 release 跑一遍）

1. 打开 4 个 ASR 模型 + 2 个 MT 模型的 HuggingFace 模型卡，确认 `license` 字段与本页一致（截图存 `docs/` 或发行记录）。
2. 确认发布包里**没有**打包任何模型权重（`unzip -l app-debug.apk | grep -E 'onnx|bin'` 只应看到 `silero_vad.onnx`）。
3. 确认 App 内「第三方与许可」可见：sherpa-onnx、ONNX Runtime、Silero VAD、以及实际用到的模型署名（NVIDIA Canary = CC BY 4.0、Helsinki-NLP = CC BY 4.0）。
4. 若商业化：确认 **NLLB 不随包、不由官方源分发**；或已拿到 Meta 商业授权。
5. 更新本页顶部的「整理日期」。

---

相关文档：[`README.md` 第三方与许可](../README.md#第三方与许可)、[`android-app/AGENTS.md`](../android-app/AGENTS.md)、[`android-app/docs/DATA_LAYOUT.md`](../android-app/docs/DATA_LAYOUT.md)。
