package com.yg.frenchasr.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * `nllb_tok.bin` / `spm_tok.bin` 二进制解码器（见 `docs/TOKENIZER_BIN_FORMAT.md`）与
 * 零分配 Trie 扫描的单元测试。
 *
 * 三组用例：
 * 1. 同一份词表分别写成「纯文本」和「精确字节的二进制」，两种加载方式的 encode / decode /
 *    languageId 必须逐 id 相同（覆盖 NFKC 全角标点、空词表槽、多字节 UTF-8 / 法语重音 / CJK）；
 * 2. SPM 的「两套 ID 空间」不变量：`v` 非恒等、`v = -1` 必须落 `unkId` 而不是 piece 下标；
 *    `loadPreferBinary` 优先 `.bin`、缺失时回落 JSON；
 * 3. 畸形二进制全部抛 `IllegalArgumentException`（截断 / magic / version / 总长 / 偏移 / 合并 id）。
 */
class TokenizerBinTest {

    // ------------------------------------------------------------------ 合成二进制

    private data class SpmPiece(val p: String, val s: Double, val v: Int)

    private data class NllbBin(
        val pieces: List<String>,
        val merges: List<Pair<Int, Int>>,
        val magic: String = "NLLB",
        val version: Int = 1,
        val unk: Int = 3,
        val bos: Int = 0,
        val eos: Int = 2,
        val pad: Int = 1,
    )

    private data class SpmBin(
        val pieces: List<SpmPiece>,
        val nVocab: Int,
        val magic: String = "SPMU",
        val version: Int = 1,
        val unk: Int = 1,
        val bos: Int = -1,
        val eos: Int = 0,
        val pad: Int = 59513,
    )

    private fun poolAndOffsets(pieces: List<String>): Pair<IntArray, ByteArray> {
        val offsets = IntArray(pieces.size + 1)
        val pool = ByteArrayOutputStream()
        pieces.forEachIndexed { i, p ->
            val b = p.toByteArray(Charsets.UTF_8)
            pool.write(b, 0, b.size)
            offsets[i + 1] = offsets[i] + b.size
        }
        return offsets to pool.toByteArray()
    }

    /** 严格按格式规范 1.1 / 1.2 拼字节（小端序）。 */
    private fun buildNllbBin(spec: NllbBin): ByteArray {
        val (offsets, pool) = poolAndOffsets(spec.pieces)
        val total = HEADER + (spec.pieces.size + 1) * 4 + pool.size + spec.merges.size * 8
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(spec.magic.toByteArray(Charsets.US_ASCII))
        buf.putInt(spec.version)
        buf.putInt(spec.pieces.size)     // vocabSize
        buf.putInt(spec.merges.size)     // mergeCount
        buf.putInt(spec.unk)
        buf.putInt(spec.bos)
        buf.putInt(spec.eos)
        buf.putInt(spec.pad)
        buf.putInt(pool.size)            // utf8BytesLen
        for (o in offsets) buf.putInt(o)
        buf.put(pool)
        for ((l, r) in spec.merges) {
            buf.putInt(l)
            buf.putInt(r)
        }
        return buf.array()
    }

    /** 严格按格式规范 2.1 / 2.2 拼字节（小端序）。 */
    private fun buildSpmBin(spec: SpmBin): ByteArray {
        val (offsets, pool) = poolAndOffsets(spec.pieces.map { it.p })
        val pc = spec.pieces.size
        val total = HEADER + (pc + 1) * 4 + pool.size + pc * 4 + pc * 4
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(spec.magic.toByteArray(Charsets.US_ASCII))
        buf.putInt(spec.version)
        buf.putInt(pc)                   // pieceCount
        buf.putInt(spec.nVocab)          // nVocab
        buf.putInt(spec.unk)
        buf.putInt(spec.bos)
        buf.putInt(spec.eos)
        buf.putInt(spec.pad)
        buf.putInt(pool.size)            // utf8BytesLen
        for (o in offsets) buf.putInt(o)
        buf.put(pool)
        for (p in spec.pieces) buf.putFloat(p.s.toFloat())   // scores
        for (p in spec.pieces) buf.putInt(p.v)               // vocab ids
        return buf.array()
    }

    /** Header + offsets + UTF-8 池之后的第一个字节（NLLB 的 merges / SPM 的 scores 起点）。 */
    private fun dataOffset(pieces: List<String>): Int =
        HEADER + (pieces.size + 1) * 4 + poolAndOffsets(pieces).second.size

    private fun patchedInt(src: ByteArray, offset: Int, value: Int): ByteArray {
        val copy = src.copyOf()
        ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
        return copy
    }

    private fun patchedMagic(src: ByteArray, magic: String): ByteArray {
        val copy = src.copyOf()
        magic.toByteArray(Charsets.US_ASCII).copyInto(copy, 0)
        return copy
    }

    private fun tempDir(tag: String): File = Files.createTempDirectory(tag).toFile()

    // ------------------------------------------------------------------ 1. NLLB

    /** 与 [nllbPieces] 一一对应；下标 11 故意留空槽。 */
    private fun nllbPieces(): List<String> = listOf(
        "<s>", "<pad>", "</s>", "<unk>",  // 0..3
        "▁", "B", "o", "n", "j", "u", "r", // 4..10
        "",                                // 11 空槽（len == 0）
        "▁B", "▁Bo", "▁Bon", "jo", "jou", "jour", "▁Bonjour", // 12..18
        "é", "m", "d", "e", "c", "i", "▁médecin",             // 19..25
        "，", ",", "。", ".",                                  // 26..29
        "你", "好", "你好",                                    // 30..32
        "fra_Latn", "zho_Hans",                                // 33..34
    )

    private fun nllbMerges(): List<Pair<Int, Int>> = listOf(
        4 to 5,    // ▁ B
        12 to 6,   // ▁B o
        13 to 7,   // ▁Bo n
        8 to 6,    // j o
        15 to 9,   // jo u
        16 to 10,  // jou r
        14 to 17,  // ▁Bon jour
        30 to 31,  // 你 好
    )

    private fun writeNllbText(dir: File) {
        val vocab = StringBuilder()
        nllbPieces().forEachIndexed { id, p ->
            if (p.isNotEmpty() || id != 11) vocab.append(id).append('\t').append(p).append('\n')
        }
        // 空槽 id=11 不写行，文本加载器会自己补 ""
        File(dir, "nllb_vocab.txt").writeText(vocab.toString(), Charsets.UTF_8)

        val lines = mutableListOf("#version: 0.2", "▁ B", "▁B o", "▁Bo n", "j o")
        lines.add("zzz qqq")   // 词表外符号：文本加载器必须跳过（二进制里也不该有）
        lines.addAll(listOf("jo u", "jou r", "▁Bon jour", "你 好"))
        File(dir, "nllb_merges.txt").writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
        File(dir, "nllb_meta.txt").writeText("unk=3\nbos=0\neos=2\npad=1\n", Charsets.UTF_8)
    }

    @Test
    fun nllbBinaryMatchesTextLoader() {
        val dirTxt = tempDir("nllb-txt")
        val dirBin = tempDir("nllb-bin")
        try {
            writeNllbText(dirTxt)
            writeNllbText(dirBin)
            File(dirBin, "nllb_tok.bin").writeBytes(
                buildNllbBin(NllbBin(nllbPieces(), nllbMerges())),
            )
            // 二进制目录里删掉三份文本：load() 必须能只靠 .bin 起来
            for (name in arrayOf("nllb_vocab.txt", "nllb_merges.txt")) {
                assertTrue("测试准备失败：$name", File(dirBin, name).delete())
            }

            val fromTxt = NllbBpe.load(dirTxt)
            val fromBin = NllbBpe.load(dirBin)
            val fromBytes = NllbBpe.fromBinary(File(dirBin, "nllb_tok.bin").readBytes())

            for (bpe in listOf(fromBin, fromBytes)) {
                assertEquals("size", fromTxt.size, bpe.size)
                assertEquals("unkId", fromTxt.unkId, bpe.unkId)
                assertEquals("bosId", fromTxt.bosId, bpe.bosId)
                assertEquals("eosId", fromTxt.eosId, bpe.eosId)
                assertEquals("padId", fromTxt.padId, bpe.padId)
            }
            assertEquals(35, fromBin.size)

            // 语言 token：空格槽不能进反向表（否则 "" 会解析成 11）
            for (token in listOf("fra_Latn", "zho_Hans", "eng_Latn", "", "<unk>", "<pad>")) {
                assertEquals("languageId(\"$token\")", fromTxt.languageId(token), fromBin.languageId(token))
            }
            assertEquals(33, fromBin.languageId("fra_Latn"))
            assertEquals(34, fromBin.languageId("zho_Hans"))
            assertEquals(fromBin.unkId, fromBin.languageId("eng_Latn"))
            assertEquals(fromBin.unkId, fromBin.languageId(""))

            // 空槽（id=11）解出来是空串，且不能出现在反向表里
            assertEquals("", fromBin.decode(intArrayOf(11)))
            assertEquals("", fromBin.decode(intArrayOf(11, 11)))

            val texts = listOf(
                "Bonjour",                    // 多级合并：▁Bonjour 必须合成 id 18
                "Bonjour Bonjour",            // 空白折叠 + 两处合并
                "médecin",                    // 法语重音（é 多字节）
                "你好",                        // CJK
                "",                           // 空输入
                "  \t\n  ",                   // 纯空白 -> eos
            )
            for (text in texts) {
                assertArrayEquals(
                    "encode mismatch [$text]",
                    fromTxt.encode(text, "fra_Latn", true),
                    fromBin.encode(text, "fra_Latn", true),
                )
                assertArrayEquals(
                    "encode(no eos) mismatch [$text]",
                    fromTxt.encode(text, null, false),
                    fromBin.encode(text, null, false),
                )
                assertArrayEquals(
                    "encode(no lang) mismatch [$text]",
                    fromTxt.encode(text),
                    fromBin.encode(text),
                )
            }

            // 具体 id：▁Bonjour = 18，eos = 2
            assertArrayEquals(intArrayOf(18, 2), fromBin.encode("Bonjour"))
            // ▁(4) + 你好(32) + eos
            assertArrayEquals(intArrayOf(4, 32, 2), fromBin.encode("你好"))
            // 空白折叠后两处 ▁Bonjour
            assertArrayEquals(intArrayOf(18, 18, 2), fromBin.encode("Bonjour \u00A0 Bonjour"))
            // 纯空白 -> 只有 eos
            assertArrayEquals(intArrayOf(2), fromBin.encode("  \t\r\n  "))

            // NFKC：全角标点必须折成半角后查到 id 27（不能掉 unk 3）
            val fullWidth = fromBin.encode("，")
            val halfWidth = fromBin.encode(",")
            assertArrayEquals(intArrayOf(4, 27, 2), fullWidth)
            assertArrayEquals(halfWidth, fullWidth)
            assertFalse("全角逗号不该掉 unk", fullWidth.contains(fromBin.unkId))
            // U+3002 不是兼容字符，NFKC 后仍是「。」-> id 28
            assertArrayEquals(intArrayOf(4, 28, 2), fromBin.encode("。"))

            // decode 与文本加载器一致
            for (ids in listOf(
                fromBin.encode("Bonjour", "fra_Latn"),
                fromBin.encode("médecin"),
                fromBin.encode("你好"),
                intArrayOf(0, 1, 2, 3, 4, 11, 18),
            )) {
                assertEquals("decode mismatch [${ids.toList()}]", fromTxt.decode(ids), fromBin.decode(ids))
            }
            assertEquals("Bonjour", fromBin.decode(intArrayOf(18, 2)))
            assertEquals("你好", fromBin.decode(intArrayOf(4, 32, 2)))
        } finally {
            dirTxt.deleteRecursively()
            dirBin.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ 2. SPM

    private fun spmPieces(): List<SpmPiece> = listOf(
        SpmPiece("<unk>", 0.0, 1),
        SpmPiece("<s>", 0.0, -1),        // v = -1：不在 vocab.json
        SpmPiece("</s>", 0.0, 0),
        SpmPiece("▁", -3.0, 3),
        SpmPiece("▁bonjour", -2.0, 8703), // v 非恒等：下标 4，vocab id 8703
        SpmPiece("m", -3.0, 4242),
        SpmPiece("é", -3.0, 777),
        SpmPiece("▁médecin", -2.0, 15738),
        SpmPiece("|", -12.5, -1),
        SpmPiece("salut", 5.0, -1),      // 高分但 v = -1：必须输出 unkId，不能输出下标 9
    )

    private fun spmJson(pieces: List<SpmPiece>, nVocab: Int): String {
        val sb = StringBuilder()
        sb.append("{\"n_vocab\":").append(nVocab)
        sb.append(",\"unk\":1,\"bos\":-1,\"eos\":0,\"pad\":59513")
        sb.append(",\"pieces\":[")
        pieces.forEachIndexed { i, piece ->
            if (i > 0) sb.append(',')
            sb.append("{\"p\":\"").append(MiniJson.escape(piece.p)).append("\"")
            sb.append(",\"s\":").append(piece.s)
            sb.append(",\"v\":").append(piece.v).append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    @Test
    fun spmBinaryMatchesJsonAndTwoIdSpaceInvariant() {
        val dir = tempDir("spm-bin")
        try {
            val pieces = spmPieces()
            val jsonFile = File(dir, "spm_source.json")
            jsonFile.writeText(spmJson(pieces, 59514), Charsets.UTF_8)
            val binFile = File(dir, "spm_source.bin")
            binFile.writeBytes(buildSpmBin(SpmBin(pieces, 59514)))

            val fromJson = SpmUnigram.fromJson(jsonFile)
            val fromBin = SpmUnigram.fromBinary(binFile)
            val fromBytes = SpmUnigram.fromBinary(binFile.readBytes())

            for (spm in listOf(fromBin, fromBytes)) {
                assertEquals("size", fromJson.size, spm.size)
                assertEquals("unkId", fromJson.unkId, spm.unkId)
                assertEquals("bosId", fromJson.bosId, spm.bosId)
                assertEquals("eosId", fromJson.eosId, spm.eosId)
                assertEquals("padId", fromJson.padId, spm.padId)
            }
            assertEquals(10, fromBin.size)
            assertEquals(1, fromBin.unkId)
            assertEquals(-1, fromBin.bosId)
            assertEquals(0, fromBin.eosId)
            assertEquals(59513, fromBin.padId)

            val texts = listOf(
                "bonjour",
                "salut",
                "médecin",
                "m",
                "bonjour médecin",
                "|",
                "xyz",
                "",
                "  ",
            )
            for (text in texts) {
                assertArrayEquals(
                    "encode mismatch [$text]",
                    fromJson.encode(text),
                    fromBin.encode(text),
                )
                assertArrayEquals(
                    "encode(no eos) mismatch [$text]",
                    fromJson.encode(text, addEos = false),
                    fromBin.encode(text, addEos = false),
                )
            }

            // 两套 ID 空间：▁bonjour 的 v = 8703（不是 piece 下标 4）
            assertArrayEquals(intArrayOf(8703, 0), fromBin.encode("bonjour"))
            // ▁médecin 整片命中 -> v = 15738（不是下标 7）
            assertArrayEquals(intArrayOf(15738, 0), fromBin.encode("médecin"))
            // ▁(3) + m(v=4242) + eos
            assertArrayEquals(intArrayOf(3, 4242, 0), fromBin.encode("m"))

            // v = -1 必须落 unkId，绝不能拿 piece 下标 9 兜底
            val unkEncoded = fromBin.encode("salut")
            assertArrayEquals(intArrayOf(3, 1, 0), unkEncoded)
            assertEquals(fromBin.unkId, unkEncoded[1])
            assertNotEquals(9, unkEncoded[1])
            assertFalse("v = -1 的 piece 不能泄漏下标", unkEncoded.contains(9))

            // decode 走 v -> piece 反查表：下标 4 不是任何 v，解不出 "bonjour"
            assertEquals("bonjour", fromBin.decode(intArrayOf(8703, 0)))
            assertEquals("m", fromBin.decode(intArrayOf(3, 4242, 0)))
            assertEquals("", fromBin.decode(intArrayOf(4)))
            assertEquals("", fromBin.decode(intArrayOf(-1)))
            assertEquals("", fromBin.decode(intArrayOf(59513)))
            for (ids in listOf(
                fromBin.encode("bonjour"),
                fromBin.encode("bonjour médecin"),
                fromBin.encode("xyz"),
                intArrayOf(8703, 3, 4242, 0),
            )) {
                assertEquals("decode mismatch [${ids.toList()}]", fromJson.decode(ids), fromBin.decode(ids))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun loadPreferBinaryPrefersBinAndFallsBackToJson() {
        val dirPrefer = tempDir("spm-prefer")
        val dirFallback = tempDir("spm-fallback")
        try {
            val pieces = spmPieces()
            // —— 有 .bin 时必须用 .bin：把 m 的 v 改成 9999，encode 结果应随之变化
            val jsonPrefer = File(dirPrefer, "spm_target.json")
            jsonPrefer.writeText(spmJson(pieces, 59514), Charsets.UTF_8)
            val altered = pieces.map { if (it.p == "m") it.copy(v = 9999) else it }
            File(dirPrefer, "spm_target.bin").writeBytes(buildSpmBin(SpmBin(altered, 59514)))

            val preferred = SpmUnigram.loadPreferBinary(jsonPrefer)
            val plainJson = SpmUnigram.fromJson(jsonPrefer)
            assertArrayEquals(intArrayOf(3, 4242, 0), plainJson.encode("m"))
            assertArrayEquals("loadPreferBinary 应优先读 .bin", intArrayOf(3, 9999, 0), preferred.encode("m"))
            assertNotEquals(plainJson.encode("m").toList(), preferred.encode("m").toList())

            // —— 没有 .bin 时回落 JSON（行为与 fromJson 完全一致）
            val jsonOnly = File(dirFallback, "spm_source.json")
            jsonOnly.writeText(spmJson(pieces, 59514), Charsets.UTF_8)
            assertFalse(File(dirFallback, "spm_source.bin").isFile)
            val fallback = SpmUnigram.loadPreferBinary(jsonOnly)
            assertArrayEquals(intArrayOf(3, 4242, 0), fallback.encode("m"))
            for (text in listOf("bonjour", "médecin", "bonjour médecin", "xyz")) {
                assertArrayEquals(
                    "fallback encode mismatch [$text]",
                    SpmUnigram.fromJson(jsonOnly).encode(text),
                    fallback.encode(text),
                )
            }
        } finally {
            dirPrefer.deleteRecursively()
            dirFallback.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ 3. 畸形输入

    @Test
    fun nllbBinaryRejectsMalformedInput() {
        val pieces = listOf("<s>", "<pad>", "</s>", "<unk>", "▁", "a", "b")
        val spec = NllbBin(pieces, listOf(5 to 6))
        val good = buildNllbBin(spec)
        assertEquals(7, NllbBpe.fromBinary(good).size)

        // 截断（< 36B）
        assertThrows(IllegalArgumentException::class.java) {
            NllbBpe.fromBinary(good.copyOf(20))
        }
        // magic 不对
        assertThrows(IllegalArgumentException::class.java) {
            NllbBpe.fromBinary(patchedMagic(good, "XXXX"))
        }
        // version != 1
        assertThrows(IllegalArgumentException::class.java) {
            NllbBpe.fromBinary(patchedInt(good, 4, 2))
        }
        // 总长度不符（尾部多一个字节）
        assertThrows(IllegalArgumentException::class.java) {
            NllbBpe.fromBinary(good + byteArrayOf(0))
        }
        // 总长度不符（尾部少一个字节）
        assertThrows(IllegalArgumentException::class.java) {
            NllbBpe.fromBinary(good.copyOf(good.size - 1))
        }
        // offsets 非单调：offsets[1] = 3（"<s>"），把 offsets[2] 改成 1
        assertThrows(IllegalArgumentException::class.java) {
            NllbBpe.fromBinary(patchedInt(good, HEADER + 2 * 4, 1))
        }
        // offsets[0] != 0
        assertThrows(IllegalArgumentException::class.java) {
            NllbBpe.fromBinary(patchedInt(good, HEADER, 1))
        }
        // merge id 越界（left = vocabSize）
        assertThrows(IllegalArgumentException::class.java) {
            NllbBpe.fromBinary(patchedInt(good, dataOffset(pieces), pieces.size))
        }
        // merge id 越界（right = 负数）
        assertThrows(IllegalArgumentException::class.java) {
            NllbBpe.fromBinary(patchedInt(good, dataOffset(pieces) + 4, -1))
        }
        // 文件路径版本同样要拒绝
        val dir = tempDir("nllb-bad")
        try {
            val f = File(dir, "nllb_tok.bin")
            f.writeBytes(good.copyOf(10))
            assertThrows(IllegalArgumentException::class.java) { NllbBpe.fromBinary(f) }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun spmBinaryRejectsMalformedInput() {
        val pieces = spmPieces()
        val spec = SpmBin(pieces, 59514)
        val good = buildSpmBin(spec)
        assertEquals(pieces.size, SpmUnigram.fromBinary(good).size)

        // 截断（< 36B）
        assertThrows(IllegalArgumentException::class.java) {
            SpmUnigram.fromBinary(good.copyOf(20))
        }
        // magic 不对
        assertThrows(IllegalArgumentException::class.java) {
            SpmUnigram.fromBinary(patchedMagic(good, "NLLB"))
        }
        // version != 1
        assertThrows(IllegalArgumentException::class.java) {
            SpmUnigram.fromBinary(patchedInt(good, 4, 2))
        }
        // 总长度不符（尾部多一个字节）
        assertThrows(IllegalArgumentException::class.java) {
            SpmUnigram.fromBinary(good + byteArrayOf(0))
        }
        // offsets 非单调：offsets[1] = 5（"<unk>"），把 offsets[2] 改成 1
        assertThrows(IllegalArgumentException::class.java) {
            SpmUnigram.fromBinary(patchedInt(good, HEADER + 2 * 4, 1))
        }
        // offsets[0] != 0
        assertThrows(IllegalArgumentException::class.java) {
            SpmUnigram.fromBinary(patchedInt(good, HEADER, 1))
        }
        // vId 越界（会逼出巨型反查表）
        assertThrows(IllegalArgumentException::class.java) {
            SpmUnigram.fromBinary(patchedInt(good, dataOffset(pieces.map { it.p }) + pieces.size * 4, 100_000_000))
        }
        // nVocab 越界
        assertThrows(IllegalArgumentException::class.java) {
            SpmUnigram.fromBinary(patchedInt(good, 12, 100_000_000))
        }
        // 文件路径版本同样要拒绝
        val dir = tempDir("spm-bad")
        try {
            val f = File(dir, "spm_source.bin")
            f.writeBytes(good + byteArrayOf(0))
            assertThrows(IllegalArgumentException::class.java) { SpmUnigram.fromBinary(f) }
        } finally {
            dir.deleteRecursively()
        }
    }

    private companion object {
        /** 两种格式的头部长度（格式规范 0 / 1.2 / 2.2） */
        const val HEADER = 36
    }
}
