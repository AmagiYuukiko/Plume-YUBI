package com.yg.frenchasr.cloud

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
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
 *  - [Engine.OPUS]：opus-mt-fr-en → opus-mt-en-zh 两段级联。合计量化后约 130 MB，句子级 ~1 s。
 *  - [Engine.NLLB]：NLLB-200-distilled-600M 单跳 fr→zh。量化后约 620 MB，句级 ~1.5–3 s。
 *
 * 解码是「无 KV-cache 的整序列重算 + 贪心」，配了三条硬约束（重复惩罚 / 句末标点早停 / ASS 标签截断），
 * 因为量化后的 logits 在 EOS 与句号之间很接近，不加约束会一直吐「。。。。」。
 */
class OrtMt(private val modelsRoot: File) {

    enum class Engine(val id: String, val label: String, val short: String) {
        NONE("none", "关闭", "关闭"),
        OPUS("opus", "OPUS-MT 两段 fr→en→zh（≈130 MB）", "OPUS"),
        NLLB("nllb", "NLLB-600M 单跳 fr→zh（≈620 MB）", "NLLB"),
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

    private fun stageFiles(dir: File) = listOf(
        File(dir, "encoder.int8.onnx"),
        File(dir, "decoder.int8.onnx"),
        File(dir, "spm_source.json"),
        File(dir, "spm_target.json"),
    )

    private val nllbFiles get() = listOf(
        File(nllbDir, "encoder.int8.onnx"),
        File(nllbDir, "decoder.int8.onnx"),
        File(nllbDir, "nllb_vocab.txt"),
        File(nllbDir, "nllb_merges.txt"),
        File(nllbDir, "nllb_meta.txt"),
    )

    private class Stage(
        val enc: OrtSession,
        val dec: OrtSession,
        val src: SpmUnigram?,
        val tgt: SpmUnigram?,
        val bpe: NllbBpe?,
        val vocabSize: Int,
    ) {
        fun close() {
            runCatching { enc.close() }
            runCatching { dec.close() }
        }
    }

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
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads.coerceIn(1, 8))
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            when (engine) {
                Engine.OPUS -> {
                    stageA = openStage(opusFrEn, opts)
                    stageB = openStage(opusEnZh, opts)
                }
                Engine.NLLB -> nllb = openNllb(opts)
                Engine.NONE -> Unit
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

    private fun openStage(dir: File, opts: OrtSession.SessionOptions): Stage {
        val e = env!!
        val enc = e.createSession(File(dir, "encoder.int8.onnx").absolutePath, opts)
        val dec = e.createSession(File(dir, "decoder.int8.onnx").absolutePath, opts)
        val src = SpmUnigram.fromJson(File(dir, "spm_source.json"))
        val tgt = SpmUnigram.fromJson(File(dir, "spm_target.json"))
        return Stage(enc, dec, src, tgt, null, tgt.size)
    }

    private fun openNllb(opts: OrtSession.SessionOptions): Stage {
        val e = env!!
        val enc = e.createSession(File(nllbDir, "encoder.int8.onnx").absolutePath, opts)
        val dec = e.createSession(File(nllbDir, "decoder.int8.onnx").absolutePath, opts)
        val bpe = NllbBpe.load(nllbDir)
        return Stage(enc, dec, null, null, bpe, bpe.size)
    }

    fun translate(text: String): Result = lock.withLock {
        val t0 = System.currentTimeMillis()
        val src = text.trim()
        if (src.isEmpty()) return Result(false, "", 0, loaded.short, error = "空文本")
        if (loadError != null) return Result(false, "", 0, loaded.short, error = loadError)
        return try {
            when (loaded) {
                Engine.OPUS -> {
                    // Marian 的 decoder_start_token_id 从 config.json 读进来，落在 spm_*.json 的 pad 字段
                    // （fr-en 是 59513、en-zh 是 65000）。SP 自己的 pad_id() 是 -1，不能用。
                    // 起始写 0 (= </s>) 也能出词，但偏离训练分布，实测会出现半句截断与重复字。
                    val a = stageA ?: return Result(false, "", 0, "OPUS", error = "OPUS 模型未加载")
                    val b = stageB ?: return Result(false, "", 0, "OPUS", error = "OPUS 第二段未加载")
                    val en = runStage(a, src, a.tgt!!.padId, null, maxNew = 40)
                    // en→zh 是弱侧：整句一次性解码会在中途自认为说完（实测只出前半句），
                    // 所以第二段按逗号切分逐段译再拼回去。
                    val zh = splitClauses(en).joinToString("") { runStage(b, it, b.tgt!!.padId, null, maxNew = 40) }
                    Result(true, zh, System.currentTimeMillis() - t0, "OPUS", intermediate = en)
                }
                Engine.NLLB -> {
                    // NLLB 的 decoder_start_token_id 是 2（= eos），后面紧跟目标语言 token。
                    // 用 padId(1) 起步会明显掉质量，这是对着 config.json 核出来的。
                    // 分句同理：整句解码会漏掉逗号后的从句（实测 `Le dossier d'AMM ... , et nous
                    // surveillons un effet indésirable rare.` 只出「据说,AMM病例于3月份提交」）。
                    val z = nllb ?: return Result(false, "", 0, "NLLB", error = "NLLB 模型未加载")
                    val zh = splitClauses(src).joinToString("") {
                        runStage(z, it, z.bpe!!.eosId, "zho_Hans", maxNew = 48, srcLang = "fra_Latn")
                    }
                    Result(true, zh, System.currentTimeMillis() - t0, "NLLB")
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
        val ids: IntArray = if (stage.bpe != null) stage.bpe.encode(text, srcLang) else stage.src!!.encode(text)
        if (ids.isEmpty()) return ""
        trace?.invoke("MT_DBG src=${text.take(28)} n=${ids.size} ids=${ids.take(10)}")
        val n = ids.size
        val idArr = LongArray(n) { ids[it].toLong() }
        val maskArr = LongArray(n) { 1L }

        val encOut = stage.enc.run(
            mapOf(
                "input_ids" to OnnxTensor.createTensor(e, LongBuffer.wrap(idArr), longArrayOf(1, n.toLong())),
                "attention_mask" to OnnxTensor.createTensor(e, LongBuffer.wrap(maskArr), longArrayOf(1, n.toLong())),
            )
        )
        val hidden = encOut.use { out ->
            @Suppress("UNCHECKED_CAST")
            val arr = out[0].value as Array<Array<FloatArray>>
            val len = arr[0].size
            val dim = arr[0][0].size
            val flat = FloatArray(len * dim)
            for (i in 0 until len) System.arraycopy(arr[0][i], 0, flat, i * dim, dim)
            Triple(flat, len, dim)
        }
        val hiddenTensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(hidden.first), longArrayOf(1, hidden.second.toLong(), hidden.third.toLong()))
        trace?.invoke("MT_DBG hid len=${hidden.second} dim=${hidden.third} v=${hidden.first.take(3)}")
        val maskTensor = OnnxTensor.createTensor(e, LongBuffer.wrap(maskArr), longArrayOf(1, n.toLong()))

        val seq = ArrayList<Long>(maxNew + 2)
        seq.add(startId.toLong())
        if (tgtLang != null) {
            seq.add(stage.bpe!!.languageId(tgtLang).toLong())
        }

        val outputs = ArrayList<Long>(maxNew)
        var stop = "max"
        for (step in 0 until maxNew) {
            val cur = LongArray(seq.size) { seq[it] }
            val res = stage.dec.run(
                mapOf(
                    "decoder_input_ids" to OnnxTensor.createTensor(e, LongBuffer.wrap(cur), longArrayOf(1, cur.size.toLong())),
                    "encoder_hidden_states" to hiddenTensor,
                    "encoder_attention_mask" to maskTensor,
                )
            )
            val logits: FloatArray = res.use { out ->
                @Suppress("UNCHECKED_CAST")
                val v = out[0].value as Array<Array<FloatArray>>
                v[0][v[0].size - 1]
            }
            // 重复惩罚（最近 8 个 token）
            for (k in maxOf(0, outputs.size - 8) until outputs.size) {
                val t = outputs[k].toInt()
                if (t in logits.indices) logits[t] = if (logits[t] > 0) logits[t] / 1.15f else logits[t] * 1.15f
            }
            var best = 0
            for (i in logits.indices) if (logits[i] > logits[best]) best = i
            if (step == 0) {
                val top = logits.indices.sortedByDescending { logits[it] }.take(3)
                trace?.invoke("MT_DBG step0 top=${top.map { "$it:${"%.3f".format(logits[it])}" }} start=$startId")
            }
            if (best == stage.tgtOrBpeEos()) { stop = "eos"; break }
            outputs.add(best.toLong())
            seq.add(best.toLong())
            if (outputs.size > 4) {
                val txt = decodeIds(stage, outputs)
                if (txt.endsWith("。") || txt.endsWith(".") || txt.endsWith("？") || txt.endsWith("?")) { stop = "punct"; break }
                if (txt.contains("{")) { stop = "ass"; break }
            }
        }

        hiddenTensor.close()
        maskTensor.close()
        var out = decodeIds(stage, outputs)
        out = out.replace(Regex("\\{[^{}]*\\}"), "")
        // 截断点常正落在 '{' 上（"... 举行 {\"），这不是闭合标签，正则匹配不到，单独砍掉。
        val brace = out.indexOf('{')
        if (brace >= 0) out = out.substring(0, brace)
        out = out.replace("}", " ").replace(Regex("\\s+"), " ").trim().trim(',', '，', '、', '-').trim()
        return out
    }

    private fun Stage.tgtOrBpeEos(): Int = bpe?.eosId ?: tgt!!.eosId

    /**
     * 按逗号/分号/冒号把长句切成分句。
     *
     * NLLB-600M 与 en→zh 的 Marian 都是「句子级」训练出来的，遇到逗号多的长句时贪心解码
     * 会在中途就预测 </s>，把后半句整个丢掉。切段后逐段解，内容能保住，总耗时也几乎不变
     * （每段都短，decoder 步数之和接近原句）。太短的片段（<12 字符）跟后一段合并，避免
     * 把 `Oui,` 拆出来单独译。
     */
    private fun splitClauses(text: String, minLen: Int = 12): List<String> {
        val parts = text.split(Regex("(?<=[,;:，；：])\\s+")).filter { it.isNotBlank() }
        if (parts.size <= 1) return listOf(text)
        val merged = ArrayList<String>(parts.size)
        for (p in parts) {
            if (merged.isNotEmpty() && merged.last().length < minLen) {
                merged[merged.size - 1] = merged.last().trimEnd() + " " + p.trimStart()
            } else {
                merged.add(p)
            }
        }
        return if (merged.isEmpty()) listOf(text) else merged
    }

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
