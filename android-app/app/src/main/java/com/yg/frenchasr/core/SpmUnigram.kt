package com.yg.frenchasr.core

import java.io.File

/**
 * sentencepiece **unigram** 分词器（Marian / OPUS-MT 用的就是这种）。
 *
 * Android 上没有 sentencepiece 的原生绑定，所以由 `scripts/export_spm_json.py`
 * 把 `source.spm` / `target.spm` 导成 JSON，这里只实现推理必需的三个动作：
 * 归一化（空格 → `▁`、加 dummy prefix）、unigram 最优切分、解码。
 *
 * ## 两套 id 空间（踩过的坑）
 * sentencepiece 里 piece 的下标（0..31999）和模型 embedding 用的 id（`vocab.json`
 * 的 0..59513 / 0..65000）**不是一套**——实测只有 2 个位置碰巧相同。`▁Bonjour`
 * 的 sp 下标是 4252，而模型要的是 8703。用错了端侧就输出乱码，而 PC 上因为用
 * HF 的 MarianTokenizer（走 vocab.json）完全正常，非常难查。
 *
 * 所以 JSON 里每个 piece 额外带 `v`（vocab id），[encode] 输出 `v`，[decode]
 * 用 `v → piece` 的反查表（长度 `n_vocab`）。`unk/bos/eos/pad` 也已是 vocab 空间的 id。
 */
class SpmUnigram private constructor(
    private val pieces: Array<String>,
    private val scores: FloatArray,
    private val vIds: IntArray,
    private val idToPiece: Array<String?>,
    val unkId: Int,
    val bosId: Int,
    val eosId: Int,
    val padId: Int,
) {
    /** piece 文本 → 数组下标（= 取 scores / vIds 用） */
    private val indexOf = HashMap<String, Int>(pieces.size * 2)
    private var maxPieceLen = 1

    init {
        for (i in pieces.indices) {
            indexOf[pieces[i]] = i
            if (pieces[i].length > maxPieceLen) maxPieceLen = pieces[i].length
        }
        // 模型里可能有超长 piece，限制在合理范围即可（长 piece 几乎不会被选中）
        if (maxPieceLen > 64) maxPieceLen = 64
    }

    val size: Int get() = pieces.size

    /**
     * 文本 → id 序列（vocab 空间的 id）。
     *
     * @param addDummyPrefix 句首补 `▁`（sentencepiece 默认行为，必须为 true 才与训练一致）
     * @param addEos 末尾追加 `</s>`。Marian/OPUS-MT 的 encoder 输入需要它，
     *               但 sentencepiece 自身的 `encode()` 不加，所以单测对拍时传 false。
     */
    fun encode(text: String, addDummyPrefix: Boolean = true, addEos: Boolean = true): IntArray {
        // sentencepiece 的默认 normalization 是 nmt_nfkc：全角标点（，：！？）会被折成
        // 半角，否则这些字符会掉成 <unk>。这里用 JDK 的 NFKC 近似（实测与原生一致）。
        var s = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
        s = s.replace('\u00A0', ' ').replace('\u3000', ' ').trim()
        s = s.replace(Regex("[ \\t\\r\\n]+"), " ")
        if (s.isEmpty()) return if (addEos) intArrayOf(eosId) else IntArray(0)
        val buf = StringBuilder(s.length + 2)
        if (addDummyPrefix) buf.append('\u2581')
        for (ch in s) buf.append(if (ch == ' ') '\u2581' else ch)
        val norm = buf.toString()

        val n = norm.length
        val best = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val back = IntArray(n + 1) { -1 }
        val backIdx = IntArray(n + 1) { -1 }
        best[0] = 0f
        for (i in 0 until n) {
            if (best[i] == Float.NEGATIVE_INFINITY) continue
            val maxLen = minOf(maxPieceLen, n - i)
            var matched = false
            for (len in 1..maxLen) {
                val sub = norm.substring(i, i + len)
                val idx = indexOf[sub] ?: continue
                matched = true
                val sc = best[i] + scores[idx]
                if (sc > best[i + len]) {
                    best[i + len] = sc
                    back[i + len] = i
                    backIdx[i + len] = idx
                }
            }
            if (!matched && best[i + 1] < best[i]) {
                best[i + 1] = best[i]
                back[i + 1] = i
                backIdx[i + 1] = -1   // 单字符兜底：直接用 unkId
            }
        }
        val out = ArrayList<Int>(n / 2 + 2)
        var p = n
        while (p > 0) {
            val idx = backIdx[p]
            val v = if (idx >= 0) vIds[idx] else -1
            out.add(if (v >= 0) v else unkId)
            val prev = back[p]
            if (prev < 0 || prev == p) break
            p = prev
        }
        out.reverse()
        if (addEos) out.add(eosId)
        return out.toIntArray()
    }

    /** id 序列（vocab 空间）→ 文本（`▁` 还原成空格并去掉前导空格）。 */
    fun decode(ids: IntArray, skipSpecial: Boolean = true): String {
        val sb = StringBuilder()
        for (id in ids) {
            if (skipSpecial && (id == unkId || id == bosId || id == eosId || id == padId)) continue
            val piece = idToPiece.getOrNull(id) ?: continue
            sb.append(piece)
        }
        return sb.toString().replace('\u2581', ' ').trim()
    }

    companion object {
        fun fromJson(file: File): SpmUnigram {
            val root = MiniJson.parse(file.readText(Charsets.UTF_8)) as Map<*, *>
            val arr = root["pieces"] as List<*>
            val pieces = arrayOfNulls<String>(arr.size)
            val scores = FloatArray(arr.size)
            val vIds = IntArray(arr.size)
            var maxVid = -1
            for (i in arr.indices) {
                val o = arr[i] as Map<*, *>
                pieces[i] = (o["p"] as? String) ?: ""
                scores[i] = ((o["s"] as? Number)?.toFloat()) ?: 0f
                // v = -1 表示这个 piece 不在 vocab.json 里（导出时标上的），
                // 编码时按 unk 处理，解码时跳过——不能拿数组下标兜底，会撞 id。
                val v = ((o["v"] as? Number)?.toInt()) ?: -1
                vIds[i] = v
                if (v > maxVid) maxVid = v
            }
            val nVocab = ((root["n_vocab"] as? Number)?.toInt()) ?: (maxVid + 1)
            val idToPiece = arrayOfNulls<String>(maxOf(nVocab, maxVid + 1))
            for (i in arr.indices) {
                val v = vIds[i]
                if (v >= 0 && v in idToPiece.indices) idToPiece[v] = pieces[i]
            }
            @Suppress("UNCHECKED_CAST")
            return SpmUnigram(
                pieces = pieces as Array<String>,
                scores = scores,
                vIds = vIds,
                idToPiece = idToPiece,
                unkId = (root["unk"] as? Number)?.toInt() ?: 0,
                bosId = (root["bos"] as? Number)?.toInt() ?: -1,
                eosId = (root["eos"] as? Number)?.toInt() ?: 0,
                padId = (root["pad"] as? Number)?.toInt() ?: 0,
            )
        }
    }
}
