package com.yg.frenchasr.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * sentencepiece **unigram** 分词器（Marian / OPUS-MT 用的就是这种）。
 *
 * Android 上没有 sentencepiece 的原生绑定，所以由 `scripts/export_spm_json.py`
 * 把 `source.spm` / `target.spm` 导成 JSON，这里只实现推理必需的三个动作：
 * 归一化（空格 → `▁`、加 dummy prefix）、unigram 最优切分、解码。
 *
 * 加载优先走 `spm_source.bin` / `spm_target.bin`（见 `docs/TOKENIZER_BIN_FORMAT.md` 第 2 节），
 * 没有二进制时回落到同名 JSON（[fromJson]）。
 *
 * ## 两套 id 空间（踩过的坑 #4 / #8）
 * sentencepiece 里 piece 的下标（0..31999）和模型 embedding 用的 id（`vocab.json`
 * 的 0..59513 / 0..65000）**不是一套**——实测只有 2 个位置碰巧相同。`▁Bonjour`
 * 的 sp 下标是 4252，而模型要的是 8703。用错了端侧就输出乱码，而 PC 上因为用
 * HF 的 MarianTokenizer（走 vocab.json）完全正常，非常难查。
 *
 * 所以每个 piece 额外带 `v`（vocab id），[encode] 输出 `v`（`v < 0` 时输出 `unkId`，
 * **绝不用下标兜底**），[decode] 用 `v → piece` 的反查表（长度 `max(nVocab, maxVid + 1)`）。
 * `unk/bos/eos/pad` 也已是 vocab 空间的 id。
 *
 * ## 零分配扫描
 * piece 查找不再是 `indexOf[substring(i, i + len)]`，而是 [Trie]：并行原始数组 +
 * 二分查找子节点。DP 沿 `norm[i], norm[i+1], ...` 逐个字符下行，全程不产生临时
 * `String`（每个 piece 一次 substring 的写法在 32k piece / 长句上会持续制造垃圾）。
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
    /** piece 文本的字符 Trie（根节点 0），DP 用它代替 substring 查表 */
    private val trie: Trie

    /** 最长 piece 的字符数，上限 [MAX_PIECE_LEN]（长 piece 几乎不会被选中） */
    private val maxPieceLen: Int

    init {
        var maxLen = 1
        for (p in pieces) {
            if (p.length > maxLen) maxLen = p.length
        }
        maxPieceLen = if (maxLen > MAX_PIECE_LEN) MAX_PIECE_LEN else maxLen
        trie = Trie.build(pieces, maxPieceLen)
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
        s = WS_RE.replace(s, " ")
        if (s.isEmpty()) return if (addEos) intArrayOf(eosId) else IntArray(0)
        val buf = StringBuilder(s.length + 2)
        if (addDummyPrefix) buf.append('\u2581')
        for (ch in s) buf.append(if (ch == ' ') '\u2581' else ch)
        val norm = buf.toString()

        // unigram Viterbi：best[j] 是 norm[0, j) 的最高分，back/backIdx 记录回边
        val n = norm.length
        val best = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val back = IntArray(n + 1) { -1 }
        val backIdx = IntArray(n + 1) { -1 }
        best[0] = 0f
        for (i in 0 until n) {
            if (best[i] == Float.NEGATIVE_INFINITY) continue
            val maxLen = minOf(maxPieceLen, n - i)
            var matched = false
            var node = 0
            for (len in 1..maxLen) {
                // 沿 Trie 下走一个字符：不切片、不建 String
                node = trie.child(node, norm[i + len - 1])
                if (node < 0) break
                val idx = trie.pieceOf(node)
                if (idx < 0) continue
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

        // 回溯（最多 n 个 token，用原始数组避免 ArrayList<Int> 装箱）
        val tmp = IntArray(n)
        var cnt = 0
        var p = n
        while (p > 0) {
            val idx = backIdx[p]
            val v = if (idx >= 0) vIds[idx] else -1
            tmp[cnt++] = if (v >= 0) v else unkId
            val prev = back[p]
            if (prev < 0 || prev == p) break
            p = prev
        }
        val out = IntArray(cnt + if (addEos) 1 else 0)
        for (k in 0 until cnt) out[k] = tmp[cnt - 1 - k]
        if (addEos) out[cnt] = eosId
        return out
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

    /**
     * 字符 Trie，全部落在并行原始数组里：
     * - `childChars` / `childNodes`：所有节点的子边（同一个节点的子边连续存放、字符升序）
     * - `nodeStart` / `nodeCount`：节点 0（根）的子边区间
     * - `nodePiece`：命中 piece 的数组下标（`>= 0`），否则 `-1`
     */
    private class Trie(
        private val childChars: CharArray,
        private val childNodes: IntArray,
        private val nodeStart: IntArray,
        private val nodeCount: IntArray,
        private val nodePiece: IntArray,
    ) {
        fun pieceOf(node: Int): Int = nodePiece[node]

        /** 子节点二分查找；找不到返回 `-1`。 */
        fun child(node: Int, c: Char): Int {
            var lo = nodeStart[node]
            var hi = lo + nodeCount[node] - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val mc = childChars[mid]
                if (mc < c) lo = mid + 1
                else if (mc > c) hi = mid - 1
                else return childNodes[mid]
            }
            return -1
        }

        companion object {
            /**
             * 用排好序的 piece 下标递归建 Trie：同一个前缀总在连续区间里，
             * 因此每个节点的子边天然连续且字符升序，不需要运行时再排序。
             */
            fun build(pieces: Array<String>, maxPieceLen: Int): Trie {
                val b = Builder(pieces, maxPieceLen)
                b.fill(0, 0, b.order.size, 0)
                return Trie(
                    childChars = b.childChar.toCharArray(),
                    childNodes = b.childNode.toArray(),
                    nodeStart = b.nodeStart.toArray(),
                    nodeCount = b.nodeCount.toArray(),
                    nodePiece = b.nodePiece.toArray(),
                )
            }
        }
    }

    /**
     * 建 Trie 的可变缓冲。只在加载时用一次，[encode] 完全不碰它。
     */
    private class Builder(private val pieces: Array<String>, maxPieceLen: Int) {
        /** 参与建树的 piece 下标，按 piece 文本升序（等长文本按原下标升序） */
        val order: Array<Int>

        val nodeStart = IntVec()
        val nodeCount = IntVec()
        val nodePiece = IntVec()
        val childChar = IntVec()
        val childNode = IntVec()

        init {
            val idx = ArrayList<Int>(pieces.size)
            for (i in pieces.indices) {
                val l = pieces[i].length
                // 超过 maxPieceLen 的 piece 在旧实现的 DP 里永远匹配不到（substring 上界
                // 就是 maxPieceLen），不建进 Trie 既省内存也避免深递归。
                if (l in 1..maxPieceLen) idx.add(i)
            }
            val arr = idx.toTypedArray()
            arr.sortWith(compareBy { pieces[it] })
            order = arr
            newNode()   // 根节点 = 0
        }

        fun newNode(): Int {
            val id = nodePiece.size
            nodeStart.add(0)
            nodeCount.add(0)
            nodePiece.add(-1)
            return id
        }

        /**
         * 填充节点 [node]：区间 `[lo, hi)` 内的 piece 共享前 [depth] 个字符。
         */
        fun fill(node: Int, lo: Int, hi: Int, depth: Int) {
            // 区间前缀处是「长度正好等于 depth」的 piece（字典序短串在前）。
            // 同一个 piece 文本可能出现多次：与旧的 HashMap 一致，下标大的后者覆盖前者。
            var t = lo
            var terminal = -1
            while (t < hi && pieces[order[t]].length == depth) {
                terminal = order[t]
                t++
            }
            nodePiece.set(node, terminal)
            if (t >= hi) return

            // 第一遍：按首字符分组，先给所有子节点占好连续区间（子边块必须在递归前定下来）
            val firstChild = childNode.size
            var g = t
            while (g < hi) {
                val c = pieces[order[g]][depth]
                var e = g + 1
                while (e < hi && pieces[order[e]][depth] == c) e++
                childChar.add(c.code)
                childNode.add(newNode())
                g = e
            }
            nodeStart.set(node, firstChild)
            nodeCount.set(node, childNode.size - firstChild)

            // 第二遍：递归填子节点（新追加的子边只会落在本节点区块之后）
            g = t
            var ci = firstChild
            while (g < hi) {
                val c = pieces[order[g]][depth]
                var e = g + 1
                while (e < hi && pieces[order[e]][depth] == c) e++
                fill(childNode[ci], g, e, depth + 1)
                ci++
                g = e
            }
        }
    }

    /** 极简可变 Int 缓冲（加载期专用，避免 `ArrayList<Int>` 的装箱）。 */
    private class IntVec(initial: Int = 32) {
        private var data = IntArray(initial)
        var size = 0
            private set

        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(data.size shl 1)
            data[size++] = v
        }

        operator fun get(i: Int): Int = data[i]

        operator fun set(i: Int, v: Int) {
            data[i] = v
        }

        fun toArray(): IntArray = data.copyOf(size)

        fun toCharArray(): CharArray = CharArray(size) { data[it].toChar() }
    }

    companion object {
        /** 二进制头部固定 36 字节（见格式规范 2.2）。 */
        private const val HEADER_SIZE = 36

        /** 解析 spm_tok.bin 的头部 magic（ASCII `SPMU`）。 */
        private const val MAGIC = "SPMU"
        private const val FORMAT_VERSION = 1

        /** 旧实现里 substring 的字符数上界，超过的 piece 在 DP 中永远匹配不到 */
        private const val MAX_PIECE_LEN = 64

        /**
         * `nVocab` / `v` 的合理上界：真实 Marian 词表 ≤ 65k（NLLB 也才 256k），
         * 这里只拦畸形头部（u32 可到 40 亿）导致的巨型反查表分配。
         */
        private const val MAX_VOCAB_ID = 2_000_000

        /** 空白的折叠正则：编译一次复用，别在每次 `encode()` 里 new。 */
        private val WS_RE = Regex("[ \\t\\r\\n]+")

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
            @Suppress("UNCHECKED_CAST")
            return SpmUnigram(
                pieces = pieces as Array<String>,
                scores = scores,
                vIds = vIds,
                idToPiece = buildIdToPiece(pieces as Array<String>, vIds, nVocab),
                unkId = (root["unk"] as? Number)?.toInt() ?: 0,
                bosId = (root["bos"] as? Number)?.toInt() ?: -1,
                eosId = (root["eos"] as? Number)?.toInt() ?: 0,
                padId = (root["pad"] as? Number)?.toInt() ?: 0,
            )
        }

        /**
         * 优先加载 `jsonFile` 的同名兄弟二进制（`spm_source.json` → `spm_source.bin`），
         * 没有 `.bin` 时回落到 JSON。
         */
        fun loadPreferBinary(jsonFile: File): SpmUnigram {
            val bin = File(jsonFile.parentFile, jsonFile.nameWithoutExtension + ".bin")
            if (bin.isFile) return fromBinary(bin)
            return fromJson(jsonFile)
        }

        /** 从文件读 `spm_tok.bin`（格式规范第 2 节）。 */
        fun fromBinary(file: File): SpmUnigram = fromBinary(file.readBytes())

        /**
         * 从内存字节解析 `spm_tok.bin`（格式规范第 2 节，小端序）。
         *
         * 布局：`Header(36B) | offsets((pieceCount+1)*u32) | UTF-8 pool | scores(pieceCount*f32)
         * | vIds(pieceCount*i32)`。
         *
         * @throws IllegalArgumentException 长度 / magic / version / 偏移 / vId 任一不合法
         */
        fun fromBinary(bytes: ByteArray): SpmUnigram {
            if (bytes.size < HEADER_SIZE) {
                throw IllegalArgumentException(
                    "spm_tok.bin 太短：${bytes.size}B < ${HEADER_SIZE}B",
                )
            }
            if (!hasMagic(bytes)) {
                throw IllegalArgumentException("spm_tok.bin magic 不是 \"$MAGIC\"")
            }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val version = u32(buf, 4)
            if (version != FORMAT_VERSION.toLong()) {
                throw IllegalArgumentException("spm_tok.bin 版本不支持：$version（期望 $FORMAT_VERSION）")
            }
            val pieceCount = u32(buf, 8)
            val nVocab = u32(buf, 12)
            val unkId = buf.getInt(16)
            val bosId = buf.getInt(20)
            val eosId = buf.getInt(24)
            val padId = buf.getInt(28)
            val utf8Len = u32(buf, 32)

            val expected = HEADER_SIZE.toLong() + (pieceCount + 1L) * 4L + utf8Len + pieceCount * 8L
            if (expected != bytes.size.toLong()) {
                throw IllegalArgumentException(
                    "spm_tok.bin 长度不符：期望 ${expected}B，实际 ${bytes.size}B",
                )
            }
            val pc = pieceCount.toInt()
            if (nVocab > MAX_VOCAB_ID.toLong()) {
                throw IllegalArgumentException("spm_tok.bin nVocab 越界：$nVocab")
            }

            // ---- offsets：offsets[0] == 0、offsets[pc] == utf8Len、单调不减、不越界
            val offsets = IntArray(pc + 1)
            var prev = 0L
            for (i in 0..pc) {
                val off = u32(buf, HEADER_SIZE + i * 4)
                if (off > utf8Len) {
                    throw IllegalArgumentException("spm_tok.bin offsets[$i]=$off 超出 UTF-8 池长度 $utf8Len")
                }
                if (off < prev) {
                    throw IllegalArgumentException("spm_tok.bin offsets 非单调：offsets[$i]=$off < $prev")
                }
                if (i == 0 && off != 0L) {
                    throw IllegalArgumentException("spm_tok.bin offsets[0] 必须为 0，实际 $off")
                }
                prev = off
                offsets[i] = off.toInt()
            }
            if (prev != utf8Len) {
                throw IllegalArgumentException("spm_tok.bin offsets[$pc]=$prev，期望 $utf8Len")
            }

            // ---- UTF-8 扁平池
            val poolBase = HEADER_SIZE + (pc + 1) * 4
            val pieces = Array(pc) { i ->
                val start = offsets[i]
                val len = offsets[i + 1] - start
                if (len == 0) "" else String(bytes, poolBase + start, len, Charsets.UTF_8)
            }

            // ---- scores (f32) + vocab ids (i32)
            val scoresBase = poolBase + utf8Len.toInt()
            val scores = FloatArray(pc) { i -> buf.getFloat(scoresBase + i * 4) }
            val vIdsBase = scoresBase + pc * 4
            val vIds = IntArray(pc) { i ->
                val v = buf.getInt(vIdsBase + i * 4)
                if (v > MAX_VOCAB_ID) {
                    throw IllegalArgumentException("spm_tok.bin vIds[$i]=$v 越界")
                }
                v
            }

            return SpmUnigram(
                pieces = pieces,
                scores = scores,
                vIds = vIds,
                idToPiece = buildIdToPiece(pieces, vIds, nVocab.toInt()),
                unkId = unkId,
                bosId = bosId,
                eosId = eosId,
                padId = padId,
            )
        }

        /**
         * 反查表：`v -> piece`。只对 `v >= 0` 写表（`v == -1` 是「不在 vocab.json」），
         * 长度取 `max(nVocab, maxVid + 1)`，与 JSON 路径完全一致。
         */
        private fun buildIdToPiece(
            pieces: Array<String>,
            vIds: IntArray,
            nVocab: Int,
        ): Array<String?> {
            var maxVid = -1
            for (v in vIds) {
                if (v > maxVid) maxVid = v
            }
            val size = if (maxVid + 1 > nVocab) maxVid + 1 else nVocab
            val idToPiece = arrayOfNulls<String>(if (size > 0) size else 0)
            for (i in pieces.indices) {
                val v = vIds[i]
                if (v >= 0 && v < idToPiece.size) idToPiece[v] = pieces[i]
            }
            return idToPiece
        }

        private fun hasMagic(bytes: ByteArray): Boolean {
            for (i in 0 until 4) {
                if ((bytes[i].toInt() and 0xFF) != MAGIC[i].code) return false
            }
            return true
        }

        /** 读小端 `u32`：`int and 0xFFFFFFFFL`，避免符号位把偏移读成负数。 */
        private fun u32(buf: ByteBuffer, offset: Int): Long =
            buf.getInt(offset).toLong() and 0xFFFFFFFFL
    }
}
