package com.yg.frenchasr.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * NLLB 的 sentencepiece **BPE** 分词器。
 *
 * 数据来源有两种，优先二进制：
 * - `nllb_tok.bin`：见 `docs/TOKENIZER_BIN_FORMAT.md` 第 1 节。扁平 UTF-8 字节池 + 原始数组，
 *   加载时没有 `BufferedReader` / `String.split` / `HashMap<Long, Int>`；
 * - `nllb_vocab.txt` + `nllb_merges.txt` + `nllb_meta.txt`：旧文本格式，保留作兜底。
 *
 * 51 万条合并规则存放在 [LongIntMap]（`LongArray` + `IntArray` 开放寻址表）里，
 * `encode()` 的合并循环查 rank 时不会产生任何 `Long` / `Int` 装箱。
 *
 * 只在「一句话」的粒度上用，所以用最朴素的 pair 合并，不做缓存。
 */
class NllbBpe private constructor(
    private val pieces: Array<String>,
    private val idOf: HashMap<String, Int>,
    private val rankOf: LongIntMap,
    val unkId: Int,
    val bosId: Int,
    val eosId: Int,
    val padId: Int,
) {
    val size: Int get() = pieces.size

    /** 查语言 token（如 `fra_Latn` / `zho_Hans`）的 id。 */
    fun languageId(token: String): Int = idOf[token] ?: unkId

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
        s = WS_RE.replace(s, " ")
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
            var k = 0
            val last = syms.size - 1
            while (k < last) {
                val a = idOf[syms[k]] ?: -1
                if (a >= 0) {
                    val b = idOf[syms[k + 1]] ?: -1
                    if (b >= 0) {
                        // 原始表查询：命中返回 rank，未命中返回 -1，全程无装箱
                        val r = rankOf.get(pairKey(a, b))
                        if (r >= 0 && r < bestRank) {
                            bestRank = r
                            bestPos = k
                        }
                    }
                }
                k++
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

    /**
     * 原始 `Long -> Int` 开放寻址哈希表（线性探测 + splitmix/Fibonacci 混洗）。
     *
     * 为什么不用 `HashMap<Long, Int>`：NLLB 有 51 万条规则，`HashMap.put(key, rank)` 会为
     * 每个键、每个值分别装箱；`encode()` 每轮合并的 `get` 还要再拆箱。这里用两条原始数组，
     * 键 `-1L` 作空槽哨兵（BPE 的 pairKey 恒 `>= 0L`，不会撞哨兵），未命中返回 `-1`。
     *
     * 只支持非负键；装载因子 ≤ 0.65，容量恒为 2 的幂（`idx = hash & (cap - 1)`）。
     */
    internal class LongIntMap(expectedEntries: Int) {
        private var keys: LongArray
        private var vals: IntArray
        private var cap: Int

        /** 已插入的键数量。 */
        var size: Int = 0
            private set

        init {
            var c = MIN_CAP
            val need = if (expectedEntries > 0) expectedEntries else 0
            while (need.toLong() * 100L > c.toLong() * LOAD_PERCENT) {
                if (c >= MAX_CAP) {
                    throw IllegalArgumentException("LongIntMap 条目过多：$expectedEntries")
                }
                c = c shl 1
            }
            cap = c
            keys = LongArray(c) { -1L }
            vals = IntArray(c)
        }

        /** 命中返回对应值，未命中返回 `-1`。 */
        fun get(key: Long): Int {
            val mask = cap - 1
            var idx = mix(key) and mask
            while (true) {
                val k = keys[idx]
                if (k == key) return vals[idx]
                if (k == -1L) return -1
                idx = (idx + 1) and mask
            }
        }

        /** 插入或覆盖（与 `HashMap.put` 语义一致：同一个键后者覆盖前者）。 */
        fun put(key: Long, value: Int) {
            val mask = cap - 1
            var idx = mix(key) and mask
            while (true) {
                val k = keys[idx]
                if (k == key) {
                    vals[idx] = value
                    return
                }
                if (k == -1L) {
                    keys[idx] = key
                    vals[idx] = value
                    size++
                    if (size.toLong() * 100L > cap.toLong() * LOAD_PERCENT) grow()
                    return
                }
                idx = (idx + 1) and mask
            }
        }

        private fun grow() {
            val oldKeys = keys
            val oldVals = vals
            val oldCap = cap
            if (oldCap >= MAX_CAP) throw IllegalStateException("LongIntMap 过大")
            cap = oldCap shl 1
            keys = LongArray(cap) { -1L }
            vals = IntArray(cap)
            val mask = cap - 1
            for (i in 0 until oldCap) {
                val k = oldKeys[i]
                if (k == -1L) continue
                var idx = mix(k) and mask
                while (keys[idx] != -1L) idx = (idx + 1) and mask
                keys[idx] = k
                vals[idx] = oldVals[i]
            }
        }

        private fun mix(key: Long): Int {
            // pairKey 的高 32 位是左 id、低 32 位是右 id；先乘 2^64/φ 再 splitmix64 收尾，
            // 让相邻的 (a, b) / (a, b+1) 分散到不同桶。
            var h = key * -0x61c8864680b583ebL
            h = h xor (h ushr 33)
            h *= -0x40a7b892e31b1a47L
            h = h xor (h ushr 29)
            return h.toInt()
        }

        private companion object {
            const val MIN_CAP = 8
            const val MAX_CAP = 1 shl 30
            const val LOAD_PERCENT = 65
        }
    }

    companion object {
        /** 二进制头部固定 36 字节（见格式规范 1.2）。 */
        private const val HEADER_SIZE = 36

        /** 解析 nllb_tok.bin 的头部 magic（ASCII `NLLB`）。 */
        private const val MAGIC = "NLLB"

        private const val FORMAT_VERSION = 1

        /** 空白的折叠正则：编译一次复用，别在每次 `encode()` 里 new。 */
        private val WS_RE = Regex("[ \\t\\r\\n]+")

        /** 合并键：`a` 在高的 32 位、`b` 在低的 32 位，非负 id 打包后恒 `>= 0L`。 */
        private fun pairKey(a: Int, b: Int): Long =
            (a.toLong() shl 32) or (b.toLong() and 0xFFFFFFFFL)

        /**
         * 目录优先加载 `nllb_tok.bin`；没有二进制时退回三份文本表。
         */
        fun load(dir: File): NllbBpe {
            val bin = dir.resolve("nllb_tok.bin")
            if (bin.isFile) return fromBinary(bin)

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
            // 初始容量取个一，之后按 0.65 装载因子自动翻倍
            val rankOf = LongIntMap(1 shl 12)
            var rank = 0
            dir.resolve("nllb_merges.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.isEmpty()) continue
                    val sp = line.indexOf(' ')
                    if (sp <= 0) continue
                    val a = idOf[line.substring(0, sp)] ?: continue
                    val b = idOf[line.substring(sp + 1)] ?: continue
                    rankOf.put(pairKey(a, b), rank)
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

        /** 从文件读 `nllb_tok.bin`（格式规范第 1 节）。 */
        fun fromBinary(file: File): NllbBpe = fromBinary(file.readBytes())

        /**
         * 从内存字节解析 `nllb_tok.bin`（格式规范第 1 节，小端序）。
         *
         * 布局：`Header(36B) | offsets((vocabSize+1)*u32) | UTF-8 pool | merges(mergeCount*2*i32)`。
         *
         * @throws IllegalArgumentException 长度 / magic / version / 偏移 / 合并 id 任一不合法
         */
        fun fromBinary(bytes: ByteArray): NllbBpe {
            if (bytes.size < HEADER_SIZE) {
                throw IllegalArgumentException(
                    "nllb_tok.bin 太短：${bytes.size}B < ${HEADER_SIZE}B",
                )
            }
            if (!hasMagic(bytes)) {
                throw IllegalArgumentException("nllb_tok.bin magic 不是 \"$MAGIC\"")
            }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val version = u32(buf, 4)
            if (version != FORMAT_VERSION.toLong()) {
                throw IllegalArgumentException("nllb_tok.bin 版本不支持：$version（期望 $FORMAT_VERSION）")
            }
            val vocabSize = u32(buf, 8)
            val mergeCount = u32(buf, 12)
            val unkId = buf.getInt(16)
            val bosId = buf.getInt(20)
            val eosId = buf.getInt(24)
            val padId = buf.getInt(28)
            val utf8Len = u32(buf, 32)

            val expected = HEADER_SIZE.toLong() + (vocabSize + 1L) * 4L + utf8Len + mergeCount * 8L
            if (expected != bytes.size.toLong()) {
                throw IllegalArgumentException(
                    "nllb_tok.bin 长度不符：期望 ${expected}B，实际 ${bytes.size}B",
                )
            }
            // 上面已保证 (vocabSize+1)*4 <= fileLen，因此两个计数都能安全落进 Int
            val vs = vocabSize.toInt()
            val mc = mergeCount.toInt()

            // ---- offsets：offsets[0] == 0、offsets[vs] == utf8Len、单调不减、不越界
            val offsets = IntArray(vs + 1)
            var prev = 0L
            for (i in 0..vs) {
                val off = u32(buf, HEADER_SIZE + i * 4)
                if (off > utf8Len) {
                    throw IllegalArgumentException("nllb_tok.bin offsets[$i]=$off 超出 UTF-8 池长度 $utf8Len")
                }
                if (off < prev) {
                    throw IllegalArgumentException("nllb_tok.bin offsets 非单调：offsets[$i]=$off < $prev")
                }
                if (i == 0 && off != 0L) {
                    throw IllegalArgumentException("nllb_tok.bin offsets[0] 必须为 0，实际 $off")
                }
                prev = off
                offsets[i] = off.toInt()
            }
            if (prev != utf8Len) {
                throw IllegalArgumentException("nllb_tok.bin offsets[$vs]=$prev，期望 $utf8Len")
            }

            // ---- UTF-8 扁平池：按偏移切出每个 piece（空槽 len == 0 -> ""）
            val poolBase = HEADER_SIZE + (vs + 1) * 4
            val pieces = Array(vs) { i ->
                val start = offsets[i]
                val len = offsets[i + 1] - start
                if (len == 0) "" else String(bytes, poolBase + start, len, Charsets.UTF_8)
            }
            val idOf = HashMap<String, Int>(vs + (vs shr 1))
            for (i in 0 until vs) {
                val p = pieces[i]
                // 空槽语义：不写反向表（与文本加载器一致）
                if (p.isNotEmpty()) idOf[p] = i
            }

            // ---- merges：rank = 0..mergeCount-1，直接进原始数组哈希表
            val rankOf = LongIntMap(mc)
            var pos = poolBase + utf8Len.toInt()
            for (rank in 0 until mc) {
                val left = buf.getInt(pos)
                val right = buf.getInt(pos + 4)
                pos += 8
                if (left < 0 || left >= vs || right < 0 || right >= vs) {
                    throw IllegalArgumentException(
                        "nllb_tok.bin merge[$rank] id 越界：($left, $right)，vocabSize=$vs",
                    )
                }
                rankOf.put(pairKey(left, right), rank)
            }

            return NllbBpe(
                pieces = pieces,
                idOf = idOf,
                rankOf = rankOf,
                unkId = unkId,
                bosId = bosId,
                eosId = eosId,
                padId = padId,
            )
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
