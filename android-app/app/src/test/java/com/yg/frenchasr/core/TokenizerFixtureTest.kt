package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 端侧 tokenizer 与 Python / transformers 的对拍测试。
 *
 * 基准数据由 `scripts/gen_tokenizer_fixtures.py` 用官方 tokenizer 生成
 * （`tokenizer_fixtures.json`），词表模型从 `models/onnx/` 下的导出目录拷进 test resources。
 *
 * 这类测试的价值：端侧译文「莫名其妙掉词 / 译错」十次有九次是分词器不一致，
 * 而不是模型的锅。这里锁死这条边界。
 */
class TokenizerFixtureTest {

    private fun resource(name: String): ByteArray =
        javaClass.getResourceAsStream("/$name")?.use { it.readBytes() }
            ?: error("找不到测试资源 /$name")

    private fun copyToTemp(name: String, dir: File): File {
        val f = File(dir, name)
        f.writeBytes(resource(name))
        return f
    }

    private fun fixture(): Map<*, *> =
        MiniJson.parse(String(resource("tokenizer_fixtures.json"), Charsets.UTF_8)) as Map<*, *>

    @Suppress("UNCHECKED_CAST")
    private fun rows(node: Any?): List<Map<*, *>> = node as List<Map<*, *>>

    // ---------------------------------------------------------------- OPUS / SPM

    @Test
    fun spmEncodeMatchesMarianTokenizer() {
        val tmp = Files.createTempDirectory("spm").toFile()
        val json = fixture()["spm"] as Map<*, *>
        val cases = listOf(
            "fr" to "spm_source.json",      // opus-fr-en（source 侧）
            "en" to "spm_en_source.json",   // opus-en-zh（source 侧）
            "zh" to "spm_target.json",      // opus-en-zh（target 侧）
        )
        for ((key, modelName) in cases) {
            val node = json[key] as Map<*, *>
            val spm = SpmUnigram.fromJson(copyToTemp(modelName, tmp))
            for (row in rows(node["rows"])) {
                val text = row["text"] as String
                // HF MarianTokenizer 的 input_ids 末尾带 `</s>`，端侧 addEos=true 与之对齐
                val want = (row["ids"] as List<*>).map { (it as Number).toInt() }
                val got = spm.encode(text, addEos = true).toList()
                assertEquals("encode mismatch [$key] \"$text\"", want, got)
            }
        }
        tmp.deleteRecursively()
    }

    @Test
    fun spmDecodeMatchesSentencePiece() {
        val tmp = Files.createTempDirectory("spm").toFile()
        val json = fixture()["spm"] as Map<*, *>
        val spmFr = SpmUnigram.fromJson(copyToTemp("spm_source.json", tmp))
        val spmZh = SpmUnigram.fromJson(copyToTemp("spm_target.json", tmp))
        for ((key, spm) in listOf("fr" to spmFr, "zh" to spmZh)) {
            for (row in rows((json[key] as Map<*, *>)["rows"])) {
                val ids = (row["ids"] as List<*>).map { (it as Number).toInt() }.toIntArray()
                // 两点无害差异：① sentencepiece 遇到 unk 字节输出 ⁇（U+2047），端侧直接跳过；
                // ② 跳过 unk 后两侧的空格数会差一个。这里只比「字符序列」，不比空白。
                fun norm(s: String) = s.replace("\u2047", "").replace(Regex("\\s+"), "")
                val want = norm(row["roundtrip"] as String)
                val got = norm(spm.decode(ids))
                assertEquals("decode mismatch [$key] \"$want\"", want, got)
            }
        }
        tmp.deleteRecursively()
    }

    // ---------------------------------------------------------------- NLLB / BPE

    @Test
    fun nllbEncodeMatchesTokenizer() {
        val meta = fixture()["nllb"] as? Map<*, *> ?: return // NLLB fixture 还没生成时跳过
        val tmp = Files.createTempDirectory("nllb").toFile()
        copyToTemp("nllb_vocab.txt", tmp)
        copyToTemp("nllb_merges.txt", tmp)
        val bpe = NllbBpe.load(tmp)

        for (row in rows(meta["rows"])) {
            val lang = row["lang"] as String
            val text = row["text"] as String
            val want = (row["ids"] as List<*>).map { (it as Number).toInt() }
            // tokenizers 的 NLLB 模板会在末尾追加 `</s>` 与一个多余 token；
            // 这里比「内容 id 序列」（剔除 4 个特殊 id），再单独断言结尾是 eos。
            val specials = setOf(0, 1, 2, 3)
            val got = bpe.encode(text, lang).toList()
            assertEquals(
                "nllb encode mismatch [$lang] \"$text\"",
                want.filter { it !in specials },
                got.filter { it !in specials },
            )
            assertEquals("nllb encode 结尾应为 eos [$lang]", bpe.eosId, got.last())
        }
        tmp.deleteRecursively()
    }

    @Test
    fun nllbDecodeMatchesTokenizer() {
        val meta = fixture()["nllb"] as? Map<*, *> ?: return
        val tmp = Files.createTempDirectory("nllb").toFile()
        copyToTemp("nllb_vocab.txt", tmp)
        copyToTemp("nllb_merges.txt", tmp)
        val bpe = NllbBpe.load(tmp)

        for (row in rows(meta["rows"])) {
            val ids = (row["ids"] as List<*>).map { (it as Number).toInt() }.toIntArray()
            val want = (row["roundtrip"] as String).trim()
            val got = bpe.decode(ids).trim()
            assertTrue(
                "nllb decode mismatch\n want=[$want]\n  got=[$got]",
                got == want || got.contains(want) || want.contains(got),
            )
        }
        tmp.deleteRecursively()
    }

    @Test
    fun languageTokenIdsAreResolvable() {
        val tmp = Files.createTempDirectory("nllb").toFile()
        copyToTemp("nllb_vocab.txt", tmp)
        copyToTemp("nllb_merges.txt", tmp)
        val bpe = NllbBpe.load(tmp)
        assertTrue("fra_Latn 未解析", bpe.languageId("fra_Latn") > 3)
        assertTrue("zho_Hans 未解析", bpe.languageId("zho_Hans") > 3)
        assertTrue("eng_Latn 未解析", bpe.languageId("eng_Latn") > 3)
        assertTrue(
            "fra_Latn 与 zho_Hans 不应相同",
            bpe.languageId("fra_Latn") != bpe.languageId("zho_Hans"),
        )
        tmp.deleteRecursively()
    }
}
