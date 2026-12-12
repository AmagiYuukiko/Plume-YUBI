package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 模型目录完整性校验（App 内下载 / 电脑拷贝后都要能识别） */
class ModelSpecsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun canaryRequiresThreeFiles() {
        val root = tmp.newFolder("models")
        val dir = File(root, ModelSpecs.CANARY.dirName).apply { mkdirs() }
        for (f in listOf("encoder.int8.onnx", "decoder.int8.onnx")) File(dir, f).writeText("x")
        assertNull(ModelSpecs.CANARY.resolve(root))
        File(dir, "tokens.txt").writeText("x")
        assertNotNull(ModelSpecs.CANARY.resolve(root))
    }

    @Test
    fun cohereRequiresEncoderData() {
        val root = tmp.newFolder("models2")
        val dir = File(root, ModelSpecs.COHERE.dirName).apply { mkdirs() }
        File(dir, "encoder.int8.onnx").writeText("x")
        File(dir, "decoder.int8.onnx").writeText("x")
        File(dir, "tokens.txt").writeText("x")
        assertNull(ModelSpecs.COHERE.resolve(root))
        File(dir, "encoder.int8.onnx.data").writeText("x")
        assertNotNull(ModelSpecs.COHERE.resolve(root))
    }

    @Test
    fun qwenAcceptsEitherDirectoryName() {
        val root = tmp.newFolder("models3")
        val oneSevenB = File(root, ModelSpecs.QWEN.dirNames[0]).apply { mkdirs() }
        for (f in listOf("conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx", "tokenizer")) {
            val t = File(oneSevenB, f)
            if (f == "tokenizer") t.mkdirs() else t.writeText("x")
        }
        assertNotNull(ModelSpecs.QWEN.resolve(root))

        val root2 = tmp.newFolder("models4")
        val zeroSix = File(root2, ModelSpecs.QWEN.dirNames[1]).apply { mkdirs() }
        for (f in listOf("conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx")) File(zeroSix, f).writeText("x")
        File(zeroSix, "tokenizer").mkdirs()
        assertNotNull(ModelSpecs.QWEN.resolve(root2))
    }

    @Test
    fun emptyDirIsIncomplete() {
        val root = tmp.newFolder("models5")
        File(root, ModelSpecs.WHISPER.dirName).mkdirs()
        assertNull(ModelSpecs.WHISPER.resolve(root))
        assertTrue(ModelSpecs.installed(root).isEmpty())
    }

    @Test
    fun urlAndLabelsLookRight() {
        val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            ModelSpecs.WHISPER.dirName + ".tar.bz2"
        assertTrue(url.endsWith("sherpa-onnx-whisper-turbo.tar.bz2"))
        assertEquals(5, ModelSpecs.all.size)
        assertEquals("cohere-2b", ModelSpecs.DEFAULT_ID)
        assertTrue(ModelSpecs.lockSupported("whisper-turbo"))
        assertTrue(!ModelSpecs.lockSupported("qwen3-asr"))
        assertTrue(!ModelSpecs.lockSupported("zipformer-stream"))
        assertTrue(ModelSpecs.ZIPFORMER_STREAM.streaming)
        assertTrue(ModelSpecs.all.filter { it.streaming } == listOf(ModelSpecs.ZIPFORMER_STREAM))
        assertTrue(ModelSpecs.CANARY.sizeText().contains("147"))
        assertTrue(ModelSpecs.QWEN.promptText().contains("热词"))
    }

    @Test
    fun zipformerStreamAcceptsInt8AndFp32FallbackAndRejectsPartial() {
        val root = tmp.newFolder("models_stream_int8")
        val dir = File(root, ModelSpecs.ZIPFORMER_STREAM.dirName).apply { mkdirs() }
        for (f in listOf(
            "encoder-epoch-99-avg-1.int8.onnx",
            "decoder-epoch-99-avg-1.int8.onnx",
            "joiner-epoch-99-avg-1.int8.onnx",
        )) {
            File(dir, f).writeText("x")
        }
        assertNull(ModelSpecs.ZIPFORMER_STREAM.resolve(root))
        File(dir, "tokens.txt").writeText("x")
        assertNotNull(ModelSpecs.ZIPFORMER_STREAM.resolve(root))

        val fp32Root = tmp.newFolder("models_stream_fp32")
        val fp32Dir = File(fp32Root, ModelSpecs.ZIPFORMER_STREAM.dirName).apply { mkdirs() }
        for (f in listOf(
            "encoder-epoch-99-avg-1.onnx",
            "decoder-epoch-99-avg-1.onnx",
            "joiner-epoch-99-avg-1.onnx",
            "tokens.txt",
        )) {
            File(fp32Dir, f).writeText("x")
        }
        assertNotNull(ModelSpecs.ZIPFORMER_STREAM.resolve(fp32Root))
        val resolved = ModelSpecs.resolveStreamingFiles(fp32Dir)
        assertNotNull(resolved)
        assertEquals("encoder-epoch-99-avg-1.onnx", resolved!!.encoder.name)
    }

    /** 给朋友看的四条特点文案必须齐全，且能据此选择（体积/内存/能力） */
    @Test
    fun everyModelHasTaglineAndAbility() {
        for (spec in ModelSpecs.all) {
            assertTrue("${spec.id} 缺少 tagline", spec.tagline.length >= 12)
            assertTrue("${spec.id} 缺少体积", spec.sizeText().contains("MB"))
            assertTrue("${spec.id} 缺少内存", spec.ramText().contains("GB") || spec.ramText().contains("MB"))
            assertTrue("${spec.id} 缺少能力说明", spec.abilityText().contains("语言"))
            assertTrue("${spec.id} 压缩体积应为正", spec.packedMb > 100)
        }
        assertEquals(listOf("最省", "锁语言", "480MB"), ModelSpecs.CANARY.tags)
        assertEquals(listOf("最准", "锁语言", "3.5GB"), ModelSpecs.COHERE.tags)
        // 收起状态那一行必须能独立看懂
        for (spec in ModelSpecs.all) {
            assertTrue("${spec.id} 摘要缺体积", spec.summaryText().contains("MB") || spec.summaryText().contains("GB"))
            assertTrue("${spec.id} 摘要缺语言", spec.summaryText().contains("语言") || spec.summaryText().contains("语种"))
            assertTrue("${spec.id} 缺标签", spec.tags.size >= 2)
        }
        // 只有 Cohere 需要大内存警告
        assertTrue(ModelSpecs.COHERE.ramMb >= 3000)
        assertTrue(ModelSpecs.all.filter { it.ramMb >= 3000 }.size == 1)
    }
}
