package com.yg.frenchasr.core

import java.io.File

/**
 * NLLB 的 sentencepiece **BPE** 分词器。
 *
 * 数据来自 `scripts/export_nllb_tokenizer.py` 导出的三张纯文本表：
 * `nllb_vocab.txt`（256k 词表）、`nllb_merges.txt`（514k 合并规则）、`nllb_meta.txt`（特殊 id）。
 *
 * 只在「一句话」的粒度上用，所以用最朴素的 pair 合并，不做缓存。
 */
class NllbBpe private constructor(
    private val pieces: Array<String>,
    private val idOf: HashMap<String, Int>,
    private val rankOf: HashMap<Long, Int>,
    val unkId: Int,
    val bosId: Int,
    val eosId: Int,
    val padId: Int,
) {
    val size: Int get() = pieces.size

    /** 查语言 token（如 `fra_Latn` / `zho_Hans`）的 id。 */
    fun languageId(token: String): Int = idOf[token] ?: unkId

    private fun pairKey(a: Int, b: Int): Long = (a.toLong() shl 32) or (b.toLong() and 0xffffffffL)

    /**
     * 文本 → id 序列（metaspace：空格 → `▁`，句首补一个 `▁`）。
     *
     * @param langToken 源语言 token（如 `fra_Latn`），NLLB 必须带
     * @param addEos 末尾追加 `</s>`；encoder 输入需要，单测对拍时传 false
     */
    fun encode(text: String, langToken: String? = null, addEos: Boolean = true): IntArray {
        val out = ArrayList<Int>(32)
        if (langToken != null) {
            idOf[langToken]?.let { out.add(it) }
        }
        // NLLB 的 tokenizer.json 里 normalizer 是 NFKC：全角标点（，：！？）会被折成
        // 半角，不折的话这些字符在词表里查不到，会掉成 <unk>（实测漏字）。
        var s = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
        s = s.replace('\u00A0', ' ').replace('\u3000', ' ').trim()
        s = s.replace(Regex("[ \\t\\r\\n]+"), " ")
        if (s.isEmpty()) {
            if (addEos) out.add(eosId)
            return out.toIntArray()
        }
        val norm = "\u2581" + s.replace(' ', '\u2581')

        // 初始切分：按码点
        val syms = ArrayList<String>(norm.length)
        var i = 0
        while (i < norm.length) {
            val cp = norm.codePointAt(i)
            val n = Character.charCount(cp)
            syms.add(norm.substring(i, i + n))
            i += n
        }

        // 反复合并 rank 最小的相邻 pair
        while (syms.size > 1) {
            var bestRank = Int.MAX_VALUE
            var bestPos = -1
            for (k in 0 until syms.size - 1) {
                val a = idOf[syms[k]] ?: continue
                val b = idOf[syms[k + 1]] ?: continue
                val r = rankOf[pairKey(a, b)] ?: continue
                if (r < bestRank) {
                    bestRank = r
                    bestPos = k
                }
            }
            if (bestPos < 0) break
            val merged = syms[bestPos] + syms[bestPos + 1]
            syms[bestPos] = merged
            syms.removeAt(bestPos + 1)
        }

        for (sym in syms) {
            out.add(idOf[sym] ?: unkId)
        }
        if (addEos) out.add(eosId)
        return out.toIntArray()
    }

    /** id 序列 → 文本（跳过特殊 token，`▁` 还原空格）。 */
    fun decode(ids: IntArray): String {
        val sb = StringBuilder()
        for (id in ids) {
            if (id <= unkId || id == bosId || id == eosId || id == padId) continue
            if (id in 0 until pieces.size) sb.append(pieces[id])
        }
        return sb.toString().replace('\u2581', ' ').trim()
    }

    companion object {
        fun load(dir: File): NllbBpe {
            val pieces = ArrayList<String>(262144)
            val idOf = HashMap<String, Int>(262144)
            dir.resolve("nllb_vocab.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.isEmpty()) continue
                    val tab = line.indexOf('\t')
                    if (tab <= 0) continue
                    val id = line.substring(0, tab).toIntOrNull() ?: continue
                    val piece = line.substring(tab + 1)
                    while (pieces.size <= id) pieces.add("")
                    pieces[id] = piece
                    if (piece.isNotEmpty()) idOf[piece] = id
                }
            }
            val rankOf = HashMap<Long, Int>(600000)
            var rank = 0
            dir.resolve("nllb_merges.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.isEmpty()) continue
                    val sp = line.indexOf(' ')
                    if (sp <= 0) continue
                    val a = idOf[line.substring(0, sp)] ?: continue
                    val b = idOf[line.substring(sp + 1)] ?: continue
                    rankOf[(a.toLong() shl 32) or (b.toLong() and 0xffffffffL)] = rank
                    rank++
                }
            }
            val meta = HashMap<String, String>()
            val mf = dir.resolve("nllb_meta.txt")
            if (mf.exists()) {
                mf.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        val eq = line.indexOf('=')
                        if (eq > 0) meta[line.substring(0, eq)] = line.substring(eq + 1).trim()
                    }
                }
            }
            return NllbBpe(
                pieces = pieces.toTypedArray(),
                idOf = idOf,
                rankOf = rankOf,
                unkId = meta["unk"]?.toIntOrNull() ?: 3,
                bosId = meta["bos"]?.toIntOrNull() ?: 0,
                eosId = meta["eos"]?.toIntOrNull() ?: 2,
                padId = meta["pad"]?.toIntOrNull() ?: 1,
            )
        }
    }
}
