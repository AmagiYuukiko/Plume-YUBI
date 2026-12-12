package com.yg.frenchasr.cloud

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.yg.frenchasr.core.MtDecode
import com.yg.frenchasr.core.NllbBpe
import com.yg.frenchasr.core.SpmUnigram
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 纯端侧离线翻译引擎（ONNX Runtime）。
 *
 * 两条链路：
 *  - [Engine.OPUS]：opus-mt-fr-en → opus-mt-en-zh 两段级联。合计量化后约 282 MB，句子级 ~1 s。
 *  - [Engine.NLLB]：NLLB-200-distilled-600M 单跳多语（默认 fr→zh）。量化后约 1.1 GB，句级 ~1.5–3 s。
 *
 * 支持两套 decoder 图形态（自动探测，向后兼容）：
 *  - KV-cache 双 session（`decoder_init.int8.onnx` + `decoder_past.int8.onnx`）：step 0 算初始 self-KV
 *    与静态 cross-KV，后续每步只喂 `[1, 1]` token，O(L) 解码；
 *  - 旧版单 session（`decoder.int8.onnx`）：整序列重算回落路径。
 *
 * 两种形态共用相同的三条硬约束（近 8 token ÷1.15 重复惩罚 / 句末标点早停 / ASS `{` 截断）与逗号分句策略。
 */
class OrtMt(private val modelsRoot: File) {

    enum class Engine(val id: String, val label: String, val short: String) {
        NONE("none", "关闭", "关闭"),
        OPUS("opus", "OPUS-MT 两段 fr→en→zh（≈282 MB）", "OPUS"),
        NLLB("nllb", "NLLB-600M 单跳多语（≈1.1 GB）", "NLLB"),
        ;

        companion object {
            fun of(id: String?): Engine = entries.firstOrNull { it.id == id } ?: NONE
        }
    }

    data class Result(
        val ok: Boolean,
        val translation: String,
        val ms: Long,
        val engine: String,
        val intermediate: String? = null,
        val error: String? = null,
    )

    private val lock = ReentrantLock()
    private var env: OrtEnvironment? = null
    private var stageA: Stage? = null
    private var stageB: Stage? = null
    private var nllb: Stage? = null
    private var loaded = Engine.NONE

    @Volatile var loadError: String? = null
        private set
    @Volatile var loadMs: Long = 0
        private set

    /** 诊断钩子：非空时把编码/隐藏态/首步 logits 回传（只在 autotest 下接）。 */
    var trace: ((String) -> Unit)? = null

    val ready: Boolean get() = loaded != Engine.NONE && loadError == null

    /** 判断某个引擎的模型文件是否齐（供 UI 显示「未安装」）。 */
    fun isInstalled(engine: Engine): Boolean = when (engine) {
        Engine.NONE -> true
        Engine.OPUS -> stageFiles(opusFrEn).all { it.exists() } && stageFiles(opusEnZh).all { it.exists() }
        Engine.NLLB -> nllbFiles.all { it.exists() }
    }

    fun requiredBytes(engine: Engine): Long = when (engine) {
        Engine.NONE -> 0L
        Engine.OPUS -> (stageFiles(opusFrEn) + stageFiles(opusEnZh)).sumOf { it.length() }
        Engine.NLLB -> nllbFiles.sumOf { it.length() }
    }

    private val opusFrEn get() = File(modelsRoot, "onnx/opus-fr-en")
    private val opusEnZh get() = File(modelsRoot, "onnx/opus-en-zh")
    private val nllbDir get() = File(modelsRoot, "onnx/nllb-600m")

    private fun hasKvCacheModels(dir: File): Boolean =
        File(dir, "decoder_init.int8.onnx").exists() && File(dir, "decoder_past.int8.onnx").exists()

    private fun stageFiles(dir: File): List<File> {
        val srcBin = File(dir, "spm_source.bin")
        val tgtBin = File(dir, "spm_target.bin")
        val decoders = if (hasKvCacheModels(dir)) {
            listOf(File(dir, "decoder_init.int8.onnx"), File(dir, "decoder_past.int8.onnx"))
        } else {
            listOf(File(dir, "decoder.int8.onnx"))
        }
        return listOf(File(dir, "encoder.int8.onnx")) + decoders + listOf(
            if (srcBin.exists()) srcBin else File(dir, "spm_source.json"),
            if (tgtBin.exists()) tgtBin else File(dir, "spm_target.json"),
        )
    }

    private val nllbFiles: List<File>
        get() {
            val bin = File(nllbDir, "nllb_tok.bin")
            val tokFiles = if (bin.exists()) {
                listOf(bin)
            } else {
                listOf(
                    File(nllbDir, "nllb_vocab.txt"),
                    File(nllbDir, "nllb_merges.txt"),
                    File(nllbDir, "nllb_meta.txt"),
                )
            }
            val decoders = if (hasKvCacheModels(nllbDir)) {
                listOf(File(nllbDir, "decoder_init.int8.onnx"), File(nllbDir, "decoder_past.int8.onnx"))
            } else {
                listOf(File(nllbDir, "decoder.int8.onnx"))
            }
            return listOf(File(nllbDir, "encoder.int8.onnx")) + decoders + tokFiles
        }

    private class Stage(
        val enc: OrtSession,
        val dec: OrtSession?,
        val decInit: OrtSession?,
        val decPast: OrtSession?,
        val kvPlan: MtDecode.KvCachePlan?,
        val src: SpmUnigram?,
        val tgt: SpmUnigram?,
        val bpe: NllbBpe?,
        val vocabSize: Int,
    ) {
        val isKvCache: Boolean get() = decInit != null && decPast != null && kvPlan != null

        fun close() {
            runCatching { enc.close() }
            runCatching { dec?.close() }
            runCatching { decInit?.close() }
            runCatching { decPast?.close() }
        }
    }

    private data class OpenedDecoders(
        val dec: OrtSession?,
        val decInit: OrtSession?,
        val decPast: OrtSession?,
        val kvPlan: MtDecode.KvCachePlan?,
    )

    fun ensure(engine: Engine, threads: Int = 4): Boolean = lock.withLock {
        if (loaded == engine && loadError == null) return true
        closeLocked()
        loaded = engine
        loadError = null
        if (engine == Engine.NONE) return true
        val t0 = System.currentTimeMillis()
        try {
            val e = OrtEnvironment.getEnvironment()
            env = e
            OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(threads.coerceIn(1, 8))
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                when (engine) {
                    Engine.OPUS -> {
                        stageA = openStage(opusFrEn, opts)
                        stageB = openStage(opusEnZh, opts)
                    }
                    Engine.NLLB -> nllb = openNllb(opts)
                    Engine.NONE -> Unit
                }
            }
            loadMs = System.currentTimeMillis() - t0
            true
        } catch (t: Throwable) {
            loadError = "${t.javaClass.simpleName}: ${t.message}"
            closeLocked()
            loaded = Engine.NONE
            false
        }
    }

    private fun openDecoders(dir: File, opts: OrtSession.SessionOptions): OpenedDecoders {
        val e = env!!
        if (hasKvCacheModels(dir)) {
            val initSess = e.createSession(File(dir, "decoder_init.int8.onnx").absolutePath, opts)
            try {
                val pastSess = e.createSession(File(dir, "decoder_past.int8.onnx").absolutePath, opts)
                try {
                    val plan = MtDecode.planKvCache(
                        initOutputs = initSess.outputNames,
                        pastInputs = pastSess.inputNames,
                        pastOutputs = pastSess.outputNames,
                    )
                    return OpenedDecoders(null, initSess, pastSess, plan)
                } catch (t: Throwable) {
                    runCatching { pastSess.close() }
                    throw t
                }
            } catch (t: Throwable) {
                runCatching { initSess.close() }
                throw t
            }
        }
        val dec = e.createSession(File(dir, "decoder.int8.onnx").absolutePath, opts)
        return OpenedDecoders(dec, null, null, null)
    }

    private fun openStage(dir: File, opts: OrtSession.SessionOptions): Stage {
        val e = env!!
        val enc = e.createSession(File(dir, "encoder.int8.onnx").absolutePath, opts)
        try {
            val decs = openDecoders(dir, opts)
            val src = SpmUnigram.loadPreferBinary(File(dir, "spm_source.json"))
            val tgt = SpmUnigram.loadPreferBinary(File(dir, "spm_target.json"))
            return Stage(enc, decs.dec, decs.decInit, decs.decPast, decs.kvPlan, src, tgt, null, tgt.size)
        } catch (t: Throwable) {
            runCatching { enc.close() }
            throw t
        }
    }

    private fun openNllb(opts: OrtSession.SessionOptions): Stage {
        val e = env!!
        val enc = e.createSession(File(nllbDir, "encoder.int8.onnx").absolutePath, opts)
        try {
            val decs = openDecoders(nllbDir, opts)
            val bpe = NllbBpe.load(nllbDir)
            return Stage(enc, decs.dec, decs.decInit, decs.decPast, decs.kvPlan, null, null, bpe, bpe.size)
        } catch (t: Throwable) {
            runCatching { enc.close() }
            throw t
        }
    }

    @JvmOverloads
    fun translate(
        text: String,
        srcLang: String = MtDecode.DEFAULT_SRC_LANG,
        tgtLang: String = MtDecode.DEFAULT_TGT_LANG,
    ): Result = lock.withLock {
        val t0 = System.currentTimeMillis()
        val src = text.trim()
        if (src.isEmpty()) return Result(false, "", 0, loaded.short, error = "空文本")
        if (loadError != null) return Result(false, "", 0, loaded.short, error = loadError)
        val resolvedSrc = MtDecode.resolveNllbLang(srcLang, MtDecode.DEFAULT_SRC_LANG)
        val resolvedTgt = MtDecode.resolveNllbLang(tgtLang, MtDecode.DEFAULT_TGT_LANG)
        return try {
            when (loaded) {
                Engine.OPUS -> {
                    if (resolvedSrc != MtDecode.DEFAULT_SRC_LANG || resolvedTgt != MtDecode.DEFAULT_TGT_LANG) {
                        return Result(
                            false,
                            "",
                            System.currentTimeMillis() - t0,
                            "OPUS",
                            error = "OPUS-MT 仅支持 fr→zh（当前请求 $resolvedSrc→$resolvedTgt），多语种请使用 NLLB",
                        )
                    }
                    // Marian 的 decoder_start_token_id 从 config.json 读进来，落在 spm_*.json 的 pad 字段
                    // （fr-en 是 59513、en-zh 是 65000）。SP 自己的 pad_id() 是 -1，不能用。
                    // 起始写 0 (= </s>) 也能出词，但偏离训练分布，实测会出现半句截断与重复字。
                    val a = stageA ?: return Result(false, "", 0, "OPUS", error = "OPUS 模型未加载")
                    val b = stageB ?: return Result(false, "", 0, "OPUS", error = "OPUS 第二段未加载")
                    val en = runStage(a, src, a.tgt!!.padId, null, maxNew = 40)
                    // en→zh 是弱侧：整句一次性解码会在中途自认为说完（实测只出前半句），
                    // 所以第二段按逗号切分逐段译再拼回去。
                    val zh = MtDecode.joinClauses(
                        MtDecode.splitClauses(en).map { runStage(b, it, b.tgt!!.padId, null, maxNew = 40) },
                        MtDecode.DEFAULT_TGT_LANG,
                    )
                    Result(true, zh, System.currentTimeMillis() - t0, "OPUS", intermediate = en)
                }
                Engine.NLLB -> {
                    // NLLB 的 decoder_start_token_id 是 2（= eos），后面紧跟目标语言 token。
                    // 用 padId(1) 起步会明显掉质量，这是对着 config.json 核出来的。
                    // 分句同理：整句解码会漏掉逗号后的从句（实测 `Le dossier d'AMM ... , et nous
                    // surveillons un effet indésirable rare.` 只出「据说,AMM病例于3月份提交」）。
                    val z = nllb ?: return Result(false, "", 0, "NLLB", error = "NLLB 模型未加载")
                    val out = MtDecode.joinClauses(
                        MtDecode.splitClauses(src).map {
                            runStage(z, it, z.bpe!!.eosId, resolvedTgt, maxNew = 48, srcLang = resolvedSrc)
                        },
                        resolvedTgt,
                    )
                    Result(true, out, System.currentTimeMillis() - t0, "NLLB")
                }
                Engine.NONE -> Result(false, "", 0, "none", error = "未选择本地引擎")
            }
        } catch (t: Throwable) {
            Result(false, "", System.currentTimeMillis() - t0, loaded.short, error = "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** 一次「编码 → 贪心解码」；[startId] 为 decoder 起始 token，[tgtLang] 非空时先塞语言 token。 */
    private fun runStage(
        stage: Stage,
        text: String,
        startId: Int,
        tgtLang: String?,
        maxNew: Int,
        srcLang: String? = null,
    ): String {
        val e = env!!
        val traceHook = trace
        val ids: IntArray = if (stage.bpe != null) stage.bpe.encode(text, srcLang) else stage.src!!.encode(text)
        if (ids.isEmpty()) return ""
        if (traceHook != null) {
            traceHook("MT_DBG src=${text.take(28)} n=${ids.size} ids=${ids.take(10)}")
        }
        val n = ids.size
        val idArr = LongArray(n) { ids[it].toLong() }
        val maskArr = LongArray(n) { 1L }
        val encShape = longArrayOf(1, n.toLong())

        val hidden = OnnxTensor.createTensor(e, LongBuffer.wrap(idArr), encShape).use { inputIdsTensor ->
            OnnxTensor.createTensor(e, LongBuffer.wrap(maskArr), encShape).use { attentionMaskTensor ->
                stage.enc.run(
                    mapOf(
                        "input_ids" to inputIdsTensor,
                        "attention_mask" to attentionMaskTensor,
                    )
                ).use { out ->
                    val t = out[0] as OnnxTensor
                    val shape = t.info.shape
                    val len = shape[1].toInt()
                    val dim = shape[2].toInt()
                    val fb = t.floatBuffer
                    val total = len * dim
                    val flat = if (fb.hasArray() && fb.arrayOffset() == 0 && fb.array().size == total) {
                        fb.array()
                    } else {
                        FloatArray(total).also { fb.get(it) }
                    }
                    Triple(flat, len, dim)
                }
            }
        }

        val seq = ArrayList<Long>(maxNew + 2)
        seq.add(startId.toLong())
        if (tgtLang != null) {
            seq.add(stage.bpe!!.languageId(tgtLang).toLong())
        }

        if (stage.isKvCache) {
            return runStageKvCache(e, stage, hidden, maskArr, encShape, seq, startId, maxNew, traceHook)
        }
        return runStageStateless(e, stage, hidden, maskArr, encShape, seq, startId, maxNew, traceHook)
    }

    private fun extractLastLogits(tensor: OnnxTensor, reuse: FloatArray?): Pair<FloatArray, Int> {
        val shape = tensor.info.shape
        if (shape.isEmpty()) return FloatArray(0) to 0
        val seqLen = if (shape.size >= 3) shape[1].toInt() else 1
        val vocabSize = shape.last().toInt()
        val buf = reuse?.takeIf { it.size == vocabSize } ?: FloatArray(vocabSize)
        if (seqLen > 0 && vocabSize > 0) {
            val fb = tensor.floatBuffer
            fb.position((seqLen - 1) * vocabSize)
            fb.get(buf, 0, vocabSize)
        }
        return buf to vocabSize
    }

    private fun runStageStateless(
        e: OrtEnvironment,
        stage: Stage,
        hidden: Triple<FloatArray, Int, Int>,
        maskArr: LongArray,
        encShape: LongArray,
        seq: MutableList<Long>,
        startId: Int,
        maxNew: Int,
        traceHook: ((String) -> Unit)?,
    ): String {
        val dec = stage.dec!!
        val outputs = ArrayList<Long>(maxNew)
        val singleToken = IntArray(1)
        var logitsBuf: FloatArray? = null
        var stop = "max"

        OnnxTensor.createTensor(
            e,
            FloatBuffer.wrap(hidden.first),
            longArrayOf(1, hidden.second.toLong(), hidden.third.toLong()),
        ).use { hiddenTensor ->
            if (traceHook != null) {
                traceHook("MT_DBG hid len=${hidden.second} dim=${hidden.third} v=${hidden.first.take(3)}")
            }
            OnnxTensor.createTensor(e, LongBuffer.wrap(maskArr), encShape).use { maskTensor ->
                for (step in 0 until maxNew) {
                    val cur = LongArray(seq.size) { seq[it] }
                    val decShape = longArrayOf(1, cur.size.toLong())
                    val (logits, vocab) = OnnxTensor.createTensor(e, LongBuffer.wrap(cur), decShape).use { decInputTensor ->
                        dec.run(
                            mapOf(
                                "decoder_input_ids" to decInputTensor,
                                "encoder_hidden_states" to hiddenTensor,
                                "encoder_attention_mask" to maskTensor,
                            )
                        ).use { out ->
                            extractLastLogits(out[0] as OnnxTensor, logitsBuf).also { logitsBuf = it.first }
                        }
                    }
                    if (vocab <= 0) { stop = "empty"; break }

                    // 重复惩罚（最近 8 个 token）+ argmax
                    val best = MtDecode.applyRepeatPenaltyAndArgmax(logits, outputs, vocab)
                    if (step == 0 && traceHook != null) {
                        val top = MtDecode.top3Indices(logits, vocab)
                        traceHook("MT_DBG step0 top=${top.map { "$it:${"%.3f".format(logits[it])}" }} start=$startId")
                    }
                    if (best == stage.tgtOrBpeEos()) { stop = "eos"; break }
                    outputs.add(best.toLong())
                    seq.add(best.toLong())
                    singleToken[0] = best
                    val tokenText = decodeSingle(stage, singleToken)
                    val reason = MtDecode.shouldStopOnToken(tokenText, outputs.size)
                    if (reason != null) { stop = reason.tag; break }
                }
            }
        }

        if (traceHook != null) {
            traceHook("MT_DBG stop=$stop n=${outputs.size}")
        }
        return MtDecode.cleanOutput(decodeIds(stage, outputs))
    }

    /** KV-cache 两阶段解码：step 0 走 decInit，step >= 1 喂单 token + selfKv + 静态 crossKv 走 decPast。 */
    private fun runStageKvCache(
        e: OrtEnvironment,
        stage: Stage,
        hidden: Triple<FloatArray, Int, Int>,
        maskArr: LongArray,
        encShape: LongArray,
        initSeq: List<Long>,
        startId: Int,
        maxNew: Int,
        traceHook: ((String) -> Unit)?,
    ): String {
        if (maxNew <= 0) return ""
        val decInit = stage.decInit!!
        val decPast = stage.decPast!!
        val plan = stage.kvPlan!!

        val outputs = ArrayList<Long>(maxNew)
        val singleToken = IntArray(1)
        var logitsBuf: FloatArray? = null
        var stop = "max"
        val eos = stage.tgtOrBpeEos()

        fun acceptStepLogits(logits: FloatArray, vocab: Int, step: Int): Int? {
            if (vocab <= 0) {
                stop = "empty"
                return null
            }
            val best = MtDecode.applyRepeatPenaltyAndArgmax(logits, outputs, vocab)
            if (step == 0 && traceHook != null) {
                val top = MtDecode.top3Indices(logits, vocab)
                traceHook("MT_DBG step0 top=${top.map { "$it:${"%.3f".format(logits[it])}" }} start=$startId kv=1")
            }
            if (best == eos) {
                stop = "eos"
                return null
            }
            outputs.add(best.toLong())
            singleToken[0] = best
            val tokenText = decodeSingle(stage, singleToken)
            val reason = MtDecode.shouldStopOnToken(tokenText, outputs.size)
            if (reason != null) {
                stop = reason.tag
                return null
            }
            return best
        }

        var initResult: OrtSession.Result? = null
        var activePastResult: OrtSession.Result? = null

        OnnxTensor.createTensor(
            e,
            FloatBuffer.wrap(hidden.first),
            longArrayOf(1, hidden.second.toLong(), hidden.third.toLong()),
        ).use { hiddenTensor ->
            if (traceHook != null) {
                traceHook("MT_DBG hid len=${hidden.second} dim=${hidden.third} v=${hidden.first.take(3)}")
            }
            OnnxTensor.createTensor(e, LongBuffer.wrap(maskArr), encShape).use { maskTensor ->
                try {
                    val initArr = LongArray(initSeq.size) { initSeq[it] }
                    val initShape = longArrayOf(1, initArr.size.toLong())
                    initResult = OnnxTensor.createTensor(e, LongBuffer.wrap(initArr), initShape).use { decInput ->
                        decInit.run(
                            mapOf(
                                "decoder_input_ids" to decInput,
                                "encoder_hidden_states" to hiddenTensor,
                                "encoder_attention_mask" to maskTensor,
                            )
                        )
                    }
                    val res0 = initResult!!
                    val initLogitsTensor = res0.get(plan.initLogitsName).orElse(null) as? OnnxTensor
                        ?: throw IllegalStateException("decoder_init 缺少输出 ${plan.initLogitsName}")
                    val (logits0, vocab0) = extractLastLogits(initLogitsTensor, logitsBuf).also { logitsBuf = it.first }
                    val firstBest = acceptStepLogits(logits0, vocab0, 0)
                    if (firstBest != null && maxNew > 1) {
                        val crossInputs = HashMap<String, OnnxTensor>(plan.crossBindings.size)
                        for (b in plan.crossBindings) {
                            val t = res0.get(b.initOutputName).orElse(null) as? OnnxTensor
                                ?: throw IllegalStateException("decoder_init 缺少交叉注意力输出 ${b.initOutputName}")
                            crossInputs[b.pastInputName] = t
                        }
                        val selfInputs = HashMap<String, OnnxTensor>(plan.selfBindings.size)
                        for (b in plan.selfBindings) {
                            val t = res0.get(b.initOutputName).orElse(null) as? OnnxTensor
                                ?: throw IllegalStateException("decoder_init 缺少自注意力输出 ${b.initOutputName}")
                            selfInputs[b.pastInputName] = t
                        }

                        val stepArr = LongArray(1)
                        val stepShape = longArrayOf(1, 1)
                        var lastToken = firstBest.toLong()

                        for (step in 1 until maxNew) {
                            stepArr[0] = lastToken
                            val pastInputs = HashMap<String, OnnxTensor>(
                                2 + (if (plan.needsEncoderHiddenStatesInPast) 1 else 0) +
                                    crossInputs.size + selfInputs.size
                            )
                            pastInputs.putAll(crossInputs)
                            pastInputs.putAll(selfInputs)
                            pastInputs["encoder_attention_mask"] = maskTensor
                            if (plan.needsEncoderHiddenStatesInPast) {
                                pastInputs["encoder_hidden_states"] = hiddenTensor
                            }

                            var stepResult: OrtSession.Result? = null
                            try {
                                stepResult = OnnxTensor.createTensor(e, LongBuffer.wrap(stepArr), stepShape).use { tokTensor ->
                                    pastInputs["decoder_input_ids"] = tokTensor
                                    decPast.run(pastInputs)
                                }
                                val pastLogitsTensor = stepResult.get(plan.pastLogitsName).orElse(null) as? OnnxTensor
                                    ?: throw IllegalStateException("decoder_past 缺少输出 ${plan.pastLogitsName}")
                                val (logits, vocab) = extractLastLogits(pastLogitsTensor, logitsBuf).also { logitsBuf = it.first }
                                val best = acceptStepLogits(logits, vocab, step) ?: break
                                lastToken = best.toLong()

                                for (b in plan.selfBindings) {
                                    val outName = b.pastOutputName
                                        ?: throw IllegalStateException("缺少 self-KV 输出映射 ${b.pastInputName}")
                                    val t = stepResult.get(outName).orElse(null) as? OnnxTensor
                                        ?: throw IllegalStateException("decoder_past 缺少输出 $outName")
                                    selfInputs[b.pastInputName] = t
                                }
                                val prev = activePastResult
                                activePastResult = stepResult
                                stepResult = null
                                runCatching { prev?.close() }
                            } finally {
                                runCatching { stepResult?.close() }
                            }
                        }
                    }
                } finally {
                    runCatching { activePastResult?.close() }
                    runCatching { initResult?.close() }
                }
            }
        }

        if (traceHook != null) {
            traceHook("MT_DBG stop=$stop n=${outputs.size} kv=1")
        }
        return MtDecode.cleanOutput(decodeIds(stage, outputs))
    }

    private fun Stage.tgtOrBpeEos(): Int = bpe?.eosId ?: tgt!!.eosId

    private fun decodeSingle(stage: Stage, singleToken: IntArray): String =
        if (stage.bpe != null) stage.bpe.decode(singleToken) else stage.tgt!!.decode(singleToken)

    private fun decodeIds(stage: Stage, ids: List<Long>): String {
        val arr = IntArray(ids.size) { ids[it].toInt() }
        return if (stage.bpe != null) stage.bpe.decode(arr) else stage.tgt!!.decode(arr)
    }

    fun close() = lock.withLock { closeLocked() }

    private fun closeLocked() {
        runCatching { stageA?.close() }
        runCatching { stageB?.close() }
        runCatching { nllb?.close() }
        stageA = null
        stageB = null
        nllb = null
        loaded = Engine.NONE
    }
}
