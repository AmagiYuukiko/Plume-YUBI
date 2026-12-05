package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 端侧翻译链路的纯逻辑测试：引擎选择规则 + 两套 tokenizer。
 * tokenizer 用临时小词表构造，避免把几百 MB 的真实资源塞进单测。
 */
class LocalMtTest {

    // ---------- 引擎选择 ----------

    @Test
    fun engineIdsCoverAllFiveAndLocalOnesAreLast() {
        assertEquals(
            listOf(
                FreeTranslateParse.GEMINI,
                FreeTranslateParse.GOOGLE,
                FreeTranslateParse.MYMEMORY,
                FreeTranslateParse.LOCAL_OPUS,
                FreeTranslateParse.LOCAL_NLLB,
            ),
            FreeTranslateParse.ENGINE_IDS,
        )
    }

    @Test
    fun localEnginesNeedNoKeyAndNoContext() {
        for (id in listOf(FreeTranslateParse.LOCAL_OPUS, FreeTranslateParse.LOCAL_NLLB)) {
            assertTrue(id, FreeTranslateParse.isLocal(id))
            assertFalse(id, FreeTranslateParse.needsKey(id))
            assertFalse(id, FreeTranslateParse.usesContext(id))
            assertTrue(id, FreeTranslateParse.label(id).contains("本地"))
            assertTrue(id, FreeTranslateParse.label(id).contains("离线"))
            assertTrue(id, FreeTranslateParse.hint(id).contains("fr→zh"))
        }
    }

    @Test
    fun cloudEnginesAreNotLocalAndUnknownFallsBackToGemini() {
        assertFalse(FreeTranslateParse.isLocal(FreeTranslateParse.GOOGLE))
        assertFalse(FreeTranslateParse.isLocal(FreeTranslateParse.MYMEMORY))
        assertFalse(FreeTranslateParse.isLocal(null))
        assertEquals(FreeTranslateParse.GEMINI, FreeTranslateParse.normalize("不存在"))
        assertTrue(FreeTranslateParse.needsKey(FreeTranslateParse.normalize("不存在")))
    }

    // ---------- OPUS-MT 的 sentencepiece ----------

    private fun tempDir(): File = Files.createTempDirectory("lmtest").toFile()

    private fun spmJson(dir: File): File {
        val pieces = listOf("<unk>", "<s>", "</s>", "<pad>", "▁bon", "jour", "▁", "le")
        val sb = StringBuilder()
        sb.append("{\"n_vocab\":8,\"pieces\":[")
        pieces.forEachIndexed { i, p ->
            if (i > 0) sb.append(',')
            // v = vocab 空间的 id。真实 Marian 里 sp 下标与 vocab id 是两套空间，
            // 这里用小词表把两者设成相同，只验证「编码/解码走 v 而不是下标」。
            sb.append("{\"p\":\"").append(p).append("\",\"s\":").append(-i.toDouble())
                .append(",\"v\":").append(i).append('}')
        }
        sb.append("],\"unk\":0,\"bos\":1,\"eos\":2,\"pad\":3}")
        return File(dir, "spm_test.json").apply { writeText(sb.toString(), Charsets.UTF_8) }
    }

    @Test
    fun spmUnigramEncodesAndDecodes() {
        val dir = tempDir()
        val spm = SpmUnigram.fromJson(spmJson(dir))

        assertEquals(8, spm.size)
        assertEquals(0, spm.unkId)
        assertEquals(2, spm.eosId)

        val ids = spm.encode("bonjour")
        assertTrue("编码结果不能为空", ids.isNotEmpty())
        assertFalse("不该出现 unk", ids.contains(spm.unkId))

        val text = spm.decode(ids)
        assertTrue("解码应还原出 bonjour，实际=$text", text.replace("▁", " ").contains("bonjour"))
    }

    @Test
    fun spmUnigramDecodeSkipsSpecialTokens() {
        val dir = tempDir()
        val spm = SpmUnigram.fromJson(spmJson(dir))
        val text = spm.decode(intArrayOf(1, 4, 5, 2))
        assertEquals("bonjour", text.replace("▁", " ").trim())
    }

    // ---------- NLLB 的 BPE ----------

    private fun nllbDir(dir: File): File {
        // 与 scripts/export_nllb_tokenizer.py 的输出格式保持一致：每行 "<id>\t<piece>"
        val vocab = listOf(
            "<s>", "<pad>", "</s>", "<unk>", "▁",
            "j", "o", "u", "r", "n", "b",
            "jour", "▁bon", "fra_Latn", "zho_Hans", "。",
            // 真实 NLLB 词表里包含所有中间合并结果，BPE 合并时会逐级查到它们
            "▁b", "▁bo", "jo", "jou",
        )
        File(dir, "nllb_vocab.txt").writeText(
            vocab.mapIndexed { i, p -> "$i\t$p" }.joinToString("\n"),
            Charsets.UTF_8,
        )
        File(dir, "nllb_merges.txt").writeText(
            listOf("#version: 0.2", "▁ b", "▁b o", "▁bo n", "j o", "jo u", "jou r").joinToString("\n"),
            Charsets.UTF_8,
        )
        File(dir, "nllb_meta.txt").writeText(
            // special_count 决定 decode 时跳过哪些 id：测试词表里只有前 4 个是真特殊 token
            "unk=3\nbos=0\neos=2\npad=1\nadd_prefix_space=True\nspecial_count=4\n",
            Charsets.UTF_8,
        )
        return dir
    }

    @Test
    fun nllbLanguageIdAndSpecials() {
        val bpe = NllbBpe.load(nllbDir(tempDir()))
        assertEquals(14, bpe.languageId("zho_Hans"))
        assertEquals(13, bpe.languageId("fra_Latn"))
        assertEquals(bpe.unkId, bpe.languageId("eng_Latn"))
        assertEquals(2, bpe.eosId)
        assertEquals(1, bpe.padId)
    }

    @Test
    fun nllbEncodeDecodeRoundTrip() {
        val bpe = NllbBpe.load(nllbDir(tempDir()))
        val ids = bpe.encode("bonjour")
        assertTrue(ids.isNotEmpty())
        assertFalse(ids.contains(0))
        val text = bpe.decode(ids).replace("▁", " ").trim()
        assertTrue("解码应还原 bonjour，实际=$text", text.contains("bonjour"))
    }
}
