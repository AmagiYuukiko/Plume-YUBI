package com.yg.frenchasr.asr

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineCanaryModelConfig
import com.k2fsa.sherpa.onnx.OfflineCohereTranscribeModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.yg.frenchasr.core.ModelKind
import com.yg.frenchasr.core.ModelSpec
import com.yg.frenchasr.core.ModelSpecs
import com.yg.frenchasr.core.StreamingModelFiles
import java.io.File

/** 单次离线推理结果：文本、耗时（ms）、模型识别出的语种码（如支持）。 */
data class TranscribeResult(
    val text: String,
    val ms: Long,
    val detectedLang: String = ""
)

/** 单次在线流式推理结果：当前累积文本、是否命中端点、本次步进耗时（ms）。 */
data class OnlineStepResult(
    val text: String,
    val isEndpoint: Boolean,
    val ms: Long
)

/**
 * 真正的推理引擎：双轨持有 OfflineRecognizer / OnlineRecognizer，串行化所有推理调用。
 * 切换模型时先 release() 旧实例再建新实例，避免 2~3.5GB 的旧模型和新的叠加导致 OOM。
 */
class SherpaEngine {

    private val lock = Any()
    private var recognizer: OfflineRecognizer? = null
    private var onlineRecognizer: OnlineRecognizer? = null

    @Volatile var spec: ModelSpec? = null; private set
    @Volatile var threads: Int = 4; private set
    @Volatile var language: String = ""; private set
    @Volatile var hotwords: String = ""; private set
    @Volatile var loadError: String? = null; private set
    @Volatile var loadMs: Long = 0; private set
    @Volatile var rebuilds: Int = 0; private set
    @Volatile var inferences: Int = 0; private set
    @Volatile var lastSwitch: String = ""; private set

    val ready: Boolean get() = recognizer != null || onlineRecognizer != null
    val isStreaming: Boolean get() = onlineRecognizer != null

    /** 语言/热词支持情况（用于 UI 提示） */
    fun promptSupport(): String = spec?.promptSupport ?: "none"

    /**
     * 确保引擎处于期望状态。
     * - Cohere / Whisper 的语言走 per-stream setOption("language", ...)，不重建；
     * - Qwen 的热词走 per-stream setOption("hotwords", ...)，不重建；
     * - Canary 的语言是构建期参数，切语言必须重建；
     * - 模型或线程数变化时重建。
     */
    fun ensure(
        modelId: String,
        modelsRoot: File,
        threads: Int,
        language: String,
        hotwords: String,
        assetManager: AssetManager? = null
    ): Boolean {
        val target = ModelSpecs.byIdOrNull(modelId) ?: return fail("未知模型 $modelId")
        val dir = target.resolve(modelsRoot) ?: return fail("模型未安装：${target.label}")
        if (!needsRebuild(ready, spec?.id, this.threads, this.language, target, threads, language)) {
            synchronized(lock) {
                if (!needsRebuild(ready, spec?.id, this.threads, this.language, target, threads, language)) {
                    this.language = language
                    this.hotwords = hotwords
                    loadError = null
                    return true
                }
            }
        }

        synchronized(lock) {
            // 先释放旧模型，再加载新模型
            releaseRecognizersLocked()
            System.gc()
            val t0 = System.currentTimeMillis()
            loadError = null
            try {
                if (target.streaming) {
                    onlineRecognizer = buildOnline(target, dir, threads)
                } else {
                    recognizer = build(target, dir, threads, language, hotwords, assetManager)
                }
                spec = target
                this.threads = threads
                this.language = language
                this.hotwords = hotwords
                loadMs = System.currentTimeMillis() - t0
                rebuilds++
                lastSwitch = "${target.short} · ${threads}线程"
                return true
            } catch (t: Throwable) {
                loadError = (t.message ?: t.javaClass.simpleName).take(400)
                return false
            }
        }
    }

    private fun fail(msg: String): Boolean {
        loadError = msg
        return false
    }

    private fun build(
        spec: ModelSpec,
        dir: File,
        threads: Int,
        language: String,
        hotwords: String,
        am: AssetManager?
    ): OfflineRecognizer {
        fun p(name: String) = File(dir, name).absolutePath
        val tokens = p("tokens.txt")
        val modelConfig: OfflineModelConfig

        // 构建期语言随模型不同：Whisper 必须留空（自动检测），否则 C++ 侧会把 "" 当成
        // 「未指定」回落到构建期语言，per-stream 再也切不回自动检测。
        val buildLang = buildTimeLanguage(spec.kind, language)

        when (spec.kind) {
            ModelKind.COHERE -> {
                val cfg = OfflineCohereTranscribeModelConfig(
                    encoder = p("encoder.int8.onnx"),
                    decoder = p("decoder.int8.onnx"),
                    language = buildLang,
                    usePunct = true,
                    useItn = true
                )
                modelConfig = OfflineModelConfig(
                    cohereTranscribe = cfg,
                    tokens = tokens,
                    numThreads = threads,
                    provider = "cpu"
                )
            }

            ModelKind.WHISPER -> {
                val cfg = OfflineWhisperModelConfig(
                    encoder = p("turbo-encoder.int8.onnx"),
                    decoder = p("turbo-decoder.int8.onnx"),
                    // 与桌面端 app/main.py 一致：Whisper 构建期恒为 ""（自动检测），
                    // 每次推理再由 resolveLanguageOption 决定是否写 per-stream language。
                    language = buildLang,
                    task = "transcribe",
                    tailPaddings = -1
                )
                modelConfig = OfflineModelConfig(
                    whisper = cfg,
                    tokens = p("turbo-tokens.txt"),
                    numThreads = threads,
                    provider = "cpu"
                )
            }

            ModelKind.QWEN -> {
                // Qwen3-ASR 在 sherpa-onnx 2.0.3 支持 per-stream setOption("hotwords", ...)，
                // 构建期置空，避免清空提示词后仍残留旧热词；每次推理按当前 hotwords 注入。
                val cfg = OfflineQwen3AsrModelConfig(
                    convFrontend = p("conv_frontend.onnx"),
                    encoder = p("encoder.int8.onnx"),
                    decoder = p("decoder.int8.onnx"),
                    tokenizer = File(dir, "tokenizer").absolutePath,
                    hotwords = ""
                )
                modelConfig = OfflineModelConfig(
                    qwen3Asr = cfg,
                    tokens = "",
                    numThreads = threads,
                    provider = "cpu"
                )
            }

            ModelKind.CANARY -> {
                // Canary 的语种是构建期参数：srcLang = tgtLang = 目标语种（不翻译，只转写）
                val lang = buildLang
                val cfg = OfflineCanaryModelConfig(
                    encoder = p("encoder.int8.onnx"),
                    decoder = p("decoder.int8.onnx"),
                    srcLang = lang,
                    tgtLang = lang,
                    usePnc = true
                )
                modelConfig = OfflineModelConfig(
                    canary = cfg,
                    tokens = tokens,
                    numThreads = threads,
                    provider = "cpu"
                )
            }

            ModelKind.ZIPFORMER_STREAM ->
                throw IllegalStateException("流式模型 ${spec.id} 必须走 buildOnline()")

            ModelKind.CLOUD ->
                throw IllegalStateException("云端模型 ${spec.id} 不走本地 SherpaEngine")
        }

        val recCfg = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = if (spec.kind == ModelKind.QWEN) 128 else 80),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search",
            maxActivePaths = 4
        )
        // 关键：模型文件全部在外部私有目录（绝对路径），必须传 null；
        // 若传了 AssetManager，sherpa-onnx 的 ReadFile 会走 AAsset 分支直接失败并 exit(255)。
        return OfflineRecognizer(null, recCfg)
    }

    private fun buildOnline(
        spec: ModelSpec,
        dir: File,
        threads: Int
    ): OnlineRecognizer {
        val files = resolveStreamingFiles(dir)
            ?: throw IllegalStateException("流式模型文件不完整：${spec.id} @ ${dir.absolutePath}")
        val transducer = OnlineTransducerModelConfig(
            encoder = files.encoder.absolutePath,
            decoder = files.decoder.absolutePath,
            joiner = files.joiner.absolutePath
        )
        val modelConfig = OnlineModelConfig(
            transducer = transducer,
            tokens = files.tokens.absolutePath,
            numThreads = threads,
            debug = false,
            provider = "cpu"
        )
        val endpointConfig = EndpointConfig(
            rule1 = EndpointRule(false, 2.4f, 0f),
            rule2 = EndpointRule(true, 1.2f, 0f),
            rule3 = EndpointRule(false, 0f, 20f)
        )
        val recCfg = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = ONLINE_SAMPLE_RATE, featureDim = 80),
            modelConfig = modelConfig,
            endpointConfig = endpointConfig,
            enableEndpoint = true,
            decodingMethod = "greedy_search",
            maxActivePaths = 4
        )
        // 关键：必须传 null，否则 sherpa-onnx 走 AssetManager 分支并 exit(255)（见 PITFALLS #1）
        return OnlineRecognizer(null, recCfg)
    }

    /** 创建在线流式解码流；未就绪或非流式模型时返回 null。 */
    fun createOnlineStream(): OnlineStream? = synchronized(lock) {
        onlineRecognizer?.createStream("")
    }

    /** 喂入 16kHz float 切片并步进流式解码，返回当前累积文本、端点状态及本次耗时。 */
    fun stepOnline(
        stream: OnlineStream,
        samples: FloatArray,
        sampleRate: Int = ONLINE_SAMPLE_RATE
    ): OnlineStepResult = synchronized(lock) {
        val rec = onlineRecognizer ?: return OnlineStepResult("", false, 0L)
        if (samples.isEmpty()) return OnlineStepResult("", false, 0L)
        val t0 = System.currentTimeMillis()
        stream.acceptWaveform(samples, sampleRate)
        while (rec.isReady(stream)) {
            rec.decode(stream)
        }
        val res = rec.getResult(stream)
        val endpoint = rec.isEndpoint(stream)
        if (endpoint) inferences++
        OnlineStepResult(
            text = res.text.trim(),
            isEndpoint = endpoint,
            ms = System.currentTimeMillis() - t0
        )
    }

    /** 流式尾段定稿：补 0.3s 尾静音 → inputFinished → 解码残余帧 → 取最终文本 → reset 流。 */
    fun flushOnline(stream: OnlineStream): OnlineStepResult = synchronized(lock) {
        val rec = onlineRecognizer ?: return OnlineStepResult("", false, 0L)
        val t0 = System.currentTimeMillis()
        stream.acceptWaveform(FloatArray(TAIL_SILENCE_SAMPLES), ONLINE_SAMPLE_RATE)
        stream.inputFinished()
        while (rec.isReady(stream)) {
            rec.decode(stream)
        }
        val res = rec.getResult(stream)
        val text = res.text.trim()
        val endpoint = rec.isEndpoint(stream)
        rec.reset(stream)
        if (text.isNotEmpty()) inferences++
        OnlineStepResult(
            text = text,
            isEndpoint = endpoint,
            ms = System.currentTimeMillis() - t0
        )
    }

    /** 重置流式解码状态（命中端点或外部 reset 时调用）。 */
    fun resetOnline(stream: OnlineStream) {
        synchronized(lock) {
            onlineRecognizer?.reset(stream)
        }
    }

    /**
     * 同步推理（详细版）。返回 [TranscribeResult]（含文本、耗时 ms 与模型上报的语种）。
     * 未就绪或输入为空时返回空文本。
     * Cohere/Whisper 支持通过 [languageOverride] 走 per-stream setOption("language", ...) 瞬时切语种。
     * 注意 Whisper 的 `""` 表示自动检测，此时**不写** language option（写了会被 C++ 回落到构建期语言）；
     * Qwen 的热词走 per-stream setOption；Canary 的语言在构建期固定。
     */
    fun transcribeDetailed(
        samples: FloatArray,
        languageOverride: String? = null
    ): TranscribeResult {
        if (samples.isEmpty()) return TranscribeResult("", 0L)
        return synchronized(lock) {
            val online = onlineRecognizer
            if (recognizer == null && online != null) {
                val t0 = System.currentTimeMillis()
                val stream = online.createStream("")
                return@synchronized try {
                    stream.acceptWaveform(samples, ONLINE_SAMPLE_RATE)
                    stream.acceptWaveform(FloatArray(TAIL_SILENCE_SAMPLES), ONLINE_SAMPLE_RATE)
                    stream.inputFinished()
                    while (online.isReady(stream)) {
                        online.decode(stream)
                    }
                    val res = online.getResult(stream)
                    inferences++
                    TranscribeResult(
                        text = res.text.trim(),
                        ms = System.currentTimeMillis() - t0,
                        detectedLang = ""
                    )
                } finally {
                    runCatching { stream.release() }
                }
            }
            val rec = recognizer ?: return TranscribeResult("", 0L)
            val kind = spec?.kind
            val t0 = System.currentTimeMillis()
            val stream = rec.createStream()
            try {
                // 只有拿到非空语言码才写 per-stream language：
                // Whisper 的 "" 表示自动检测，写进去反而会被 C++ 当成「未指定」。
                val lang = resolveLanguageOption(kind, language, languageOverride)
                if (shouldSetLanguageOption(lang)) {
                    val code = lang.orEmpty()
                    runCatching { stream.setOption("language", code) }
                        .onFailure {
                            runCatching { android.util.Log.w("ASR", "setOption(language=$code) failed", it) }
                        }
                }
                if (kind == ModelKind.QWEN) {
                    val hw = hotwords
                    if (hw.isNotBlank()) {
                        runCatching { stream.setOption("hotwords", hw) }
                    }
                }
                stream.acceptWaveform(samples, 16000)
                rec.decode(stream)
                val res = rec.getResult(stream)
                inferences++
                TranscribeResult(
                    text = res.text.trim(),
                    ms = System.currentTimeMillis() - t0,
                    detectedLang = res.lang.trim()
                )
            } finally {
                runCatching { stream.release() }
            }
        }
    }

    /**
     * 同步推理。返回 (文本, 耗时ms)。未就绪时返回空文本。
     * 委托给 [transcribeDetailed]，保持向后兼容。
     */
    fun transcribe(samples: FloatArray): Pair<String, Long> =
        transcribeDetailed(samples).let { it.text to it.ms }

    fun release() {
        synchronized(lock) {
            releaseRecognizersLocked()
            hotwords = ""
        }
    }

    private fun releaseRecognizersLocked() {
        runCatching { recognizer?.release() }
        runCatching { onlineRecognizer?.release() }
        recognizer = null
        onlineRecognizer = null
        spec = null
    }

    /** VAD 实例（每次开始采集新建，Vad 内部有状态） */
    fun makeVad(vadModelPath: String, threshold: Float, minSilence: Float, minSpeech: Float, maxSpeech: Float, am: AssetManager? = null): Vad {
        val silero = SileroVadModelConfig(
            model = vadModelPath,
            threshold = threshold,
            minSilenceDuration = minSilence,
            minSpeechDuration = minSpeech,
            windowSize = 512,
            maxSpeechDuration = maxSpeech
        )
        val cfg = VadModelConfig(
            sileroVadModelConfig = silero,
            sampleRate = 16000,
            numThreads = 1,
            provider = "cpu",
            debug = false
        )
        // 同上：VAD 模型已复制到 filesDir（绝对路径），assetManager 必须为 null
        return Vad(null, cfg)
    }

    companion object {
        const val ONLINE_SAMPLE_RATE = 16000
        const val TAIL_SILENCE_SAMPLES = 4800 // 0.3s @ 16kHz

        /** 解析流式模型目录中的 encoder / decoder / joiner / tokens.txt（纯函数，便于单测）。 */
        internal fun resolveStreamingFiles(dir: File): StreamingModelFiles? =
            ModelSpecs.resolveStreamingFiles(dir)

        /**
         * 判断配置变更是否需要重建识别器（纯逻辑，便于 JVM 单测）。
         * - Cohere / Whisper 语言、Qwen 热词均走 per-stream setOption，无需重建；
         * - Canary 语言是构建期参数（srcLang/tgtLang），改语言必须重建；
         * - Zipformer 流式只看模型与线程数；
         * - 模型或线程数变化，或尚未创建 recognizer 时必须重建。
         */
        internal fun needsRebuild(
            hasRecognizer: Boolean,
            currentModelId: String?,
            currentThreads: Int,
            currentLanguage: String,
            target: ModelSpec,
            threads: Int,
            language: String
        ): Boolean {
            if (!hasRecognizer || currentModelId != target.id || currentThreads != threads) return true
            return target.kind == ModelKind.CANARY && currentLanguage != language
        }

        /**
         * 构建期语种参数（纯逻辑，便于 JVM 单测）。
         * - Whisper / Qwen3 / Zipformer 流式：恒为 `""`（自动检测或不接语言）；
         * - Cohere：必须显式语言，空则回落 `fr`；
         * - Canary：srcLang = tgtLang，空则回落 `fr`。
         *
         * Whisper 之所以必须构建期留空：sherpa-onnx 2.0.3 里构建期设了 `fr` 后，
         * per-stream 的 `setOption("language", "")` 会被 C++ 当成「未指定」并回落到 `fr`，
         * 双语自动检测和取消锁语言都会永远卡在法语。
         */
        internal fun buildTimeLanguage(kind: ModelKind, language: String): String = when (kind) {
            ModelKind.WHISPER, ModelKind.QWEN, ModelKind.ZIPFORMER_STREAM, ModelKind.CLOUD -> ""
            ModelKind.COHERE, ModelKind.CANARY -> language.trim().ifBlank { "fr" }
        }

        /**
         * 解析单次推理要写入 stream.setOption("language", ...) 的语种参数（纯逻辑，便于 JVM 单测）。
         * 返回 null 表示该模型不支持或不应写入 language option。
         * Whisper 返回 `""` 代表自动检测，调用方必须用 [shouldSetLanguageOption] 判断后才写入。
         */
        internal fun resolveLanguageOption(
            kind: ModelKind?,
            configuredLanguage: String,
            languageOverride: String?
        ): String? {
            if (kind != ModelKind.COHERE && kind != ModelKind.WHISPER) return null
            if (kind == ModelKind.COHERE) {
                val candidate = (languageOverride ?: configuredLanguage).trim()
                return candidate.ifBlank { configuredLanguage.trim() }.takeIf { it.isNotBlank() }
            }
            // Whisper：null 用构建期配置，显式 "" 表示自动检测
            return (languageOverride ?: configuredLanguage).trim()
        }

        /** 是否真的需要调用 `stream.setOption("language", …)`：null / `""` 都不写。 */
        internal fun shouldSetLanguageOption(lang: String?): Boolean = !lang.isNullOrEmpty()
    }
}
