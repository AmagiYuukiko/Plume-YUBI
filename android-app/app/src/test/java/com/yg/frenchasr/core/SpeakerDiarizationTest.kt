package com.yg.frenchasr.core

import com.yg.frenchasr.asr.DiarizerEngine
import com.yg.frenchasr.ui.ChatAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 说话人分离纯逻辑、导出回归、设置往返与模型路径解析测试。
 */
class SpeakerDiarizationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ------------------------------------------------------------ SpeakerAssigner

    @Test
    fun assignPicksSpeakerByTotalOverlapAndNormalizesFirstAppearance() {
        val lines = listOf(
            FinalLine("f1", 0.0, 4.0, "Bonjour à tous.", "大家好。"),
            FinalLine("f2", 4.5, 8.0, "Merci d'être venus.", "感谢到来。"),
            FinalLine("f3", 8.5, 11.0, "Commençons.", "我们开始吧。"),
            FinalLine("f4", 11.5, 15.0, "Oui, volontiers.", "好的。")
        )
        val segments = listOf(
            // f1：speaker 3 重叠总时长 1.2 + 1.5 = 2.7s，speaker 1 重叠 0.6s → 归 3 → 首现 S1
            DiarizationSegment(0.0, 1.2, speaker = 3, confidence = 0.9f),
            DiarizationSegment(1.3, 1.9, speaker = 1, confidence = 0.8f),
            DiarizationSegment(2.0, 3.5, speaker = 3, confidence = 0.95f),
            // f2：speaker 1 → 次现 S2
            DiarizationSegment(4.6, 7.9, speaker = 1, confidence = 0.9f),
            // f3：speaker 3 → 已映射 S1
            DiarizationSegment(8.5, 10.8, speaker = 3, confidence = 0.92f),
            // f4：speaker 7 → 第三位出现 S3
            DiarizationSegment(11.6, 14.8, speaker = 7, confidence = 0.88f)
        )

        val assigned = SpeakerAssigner.assign(lines, segments)
        assertEquals(listOf("S1", "S2", "S1", "S3"), assigned.map { it.speakerLabel })
        // 原文与译文必须完整保留
        assertEquals("Bonjour à tous.", assigned[0].text)
        assertEquals("大家好。", assigned[0].translation)
    }

    @Test
    fun assignRejectsTinyOverlapBelowMinRatio() {
        val lines = listOf(
            FinalLine("f1", 0.0, 10.0, "Long phrase."),
            FinalLine("f2", 10.0, 12.0, "Short reply.")
        )
        val segments = listOf(
            // 与 f1 仅有 0.2s 重叠（0.2 / 10.0 = 0.02 < 0.15），不应强行标注
            DiarizationSegment(9.8, 12.0, speaker = 2)
        )

        val assigned = SpeakerAssigner.assign(lines, segments, minOverlapRatio = 0.15)
        assertEquals("", assigned[0].speakerLabel)
        assertEquals("S1", assigned[1].speakerLabel)
    }

    @Test
    fun assignFallsBackToNearestSegmentWithinMaxGap() {
        val lines = listOf(
            FinalLine("f1", 1.0, 2.0, "Near before."),
            FinalLine("f2", 5.0, 6.0, "Too far away."),
            FinalLine("f3", 2.4, 3.0, "Already labeled?", speakerLabel = "")
        )
        val segments = listOf(
            // f1 距此段 0.3s <= 0.5s，应命中；f3 直接覆盖；f2 距此段 2.0s > 0.5s，应保持未匹配
            DiarizationSegment(2.3, 3.0, speaker = 4)
        )

        val assigned = SpeakerAssigner.assign(lines, segments, maxGapSec = 0.5)
        assertEquals("S1", assigned[0].speakerLabel)
        assertEquals("", assigned[1].speakerLabel)
        assertEquals("S1", assigned[2].speakerLabel)
    }

    @Test
    fun assignLeavesUnmatchedLinesAndEmptySegmentsUntouched() {
        val original = listOf(
            FinalLine("f1", 0.0, 2.0, "Text one.", speakerLabel = "S9"),
            FinalLine("f2", 10.0, 12.0, "Text two.")
        )
        assertEquals(original, SpeakerAssigner.assign(original, emptyList()))

        val onlySecond = listOf(DiarizationSegment(10.0, 12.0, speaker = 0))
        val out = SpeakerAssigner.assign(original, onlySecond)
        assertEquals("S9", out[0].speakerLabel)
        assertEquals("Text one.", out[0].text)
        assertEquals("S1", out[1].speakerLabel)
    }

    @Test
    fun summarizeAggregatesCountsAndDurationsInAppearanceOrder() {
        val lines = listOf(
            FinalLine("f1", 0.0, 2.5, "A1", speakerLabel = "S1"),
            FinalLine("f2", 3.0, 4.5, "B1", speakerLabel = "S2"),
            FinalLine("f3", 5.0, 6.5, "A2", speakerLabel = "S1"),
            FinalLine("f4", 7.0, 9.0, "Unlabeled")
        )
        val stats = SpeakerAssigner.summarize(lines)
        assertEquals(2, stats.size)
        assertEquals("S1", stats[0].label)
        assertEquals(2, stats[0].utteranceCount)
        assertEquals(4.0, stats[0].totalSec, 1e-6)
        assertEquals("S2", stats[1].label)
        assertEquals(1, stats[1].utteranceCount)
        assertEquals(1.5, stats[1].totalSec, 1e-6)
    }

    // ------------------------------------------------------------ RAM Warning

    @Test
    fun ramWarningFlagsCohereOn8GbAndHighRatioDevices() {
        val warn8g = DiarizationModels.ramWarning(ModelSpecs.COHERE, totalRamMb = 8192)
        assertNotNull(warn8g)
        assertTrue(warn8g!!.contains("Cohere"))

        assertNull(DiarizationModels.ramWarning(ModelSpecs.COHERE, totalRamMb = 12288))
        assertNull(DiarizationModels.ramWarning(ModelSpecs.CANARY, totalRamMb = 4096))
        assertNull(DiarizationModels.ramWarning(ModelSpecs.QWEN, totalRamMb = 8192))

        // 1700 + 260 = 1960 > 2048 * 0.65 (1331.2)
        val warnLow = DiarizationModels.ramWarning(ModelSpecs.QWEN, totalRamMb = 2048)
        assertNotNull(warnLow)
        assertTrue(warnLow!!.contains("65%"))

        assertNull(DiarizationModels.ramWarning(ModelSpecs.COHERE, totalRamMb = 0))
    }

    // ------------------------------------------------------------ Model Path Resolution & Mirrors

    @Test
    fun resolvesDiarizationSubdirAndRootFallback() {
        val root = tmp.newFolder("models_diar")
        assertNull(DiarizationModels.resolve(root))

        // 仅放嵌入模型时仍未就绪
        File(root, DiarizationModels.EMB_FILE).writeText("emb")
        assertNull(DiarizationModels.resolve(root))

        // 根目录放 int8 分段模型
        val rootSegDir = File(root, DiarizationModels.SEG_DIR).apply { mkdirs() }
        val rootSeg = File(rootSegDir, "model.int8.onnx").apply { writeText("seg-int8") }
        val resolvedRoot = DiarizationModels.resolve(root)
        assertNotNull(resolvedRoot)
        assertEquals(rootSeg.absolutePath, resolvedRoot!!.segmentationModel.absolutePath)

        // diarization/ 子目录优先于根目录
        val sub = File(root, "diarization").apply { mkdirs() }
        val subSegDir = File(sub, DiarizationModels.SEG_DIR).apply { mkdirs() }
        val subSeg = File(subSegDir, "model.onnx").apply { writeText("seg-sub") }
        val subEmb = File(sub, DiarizationModels.EMB_FILE).apply { writeText("emb-sub") }
        val resolvedSub = DiarizationModels.resolve(root)
        assertNotNull(resolvedSub)
        assertEquals(subSeg.absolutePath, resolvedSub!!.segmentationModel.absolutePath)
        assertEquals(subEmb.absolutePath, resolvedSub.embeddingModel.absolutePath)
        assertTrue(DiarizationModels.isInstalled(root))
    }

    @Test
    fun mirrorCandidatesOrderAndDeduplicate() {
        val segMirrors = DiarizationModels.segmentationCandidates("https://mirror.example.com/diar")
        assertEquals(4, segMirrors.size)
        assertEquals("自定义镜像", segMirrors[0].name)
        assertTrue(segMirrors[0].url.endsWith("/${DiarizationModels.SEG_ARCHIVE}"))
        assertEquals(DiarizationModels.SEG_GITHUB_URL, segMirrors[1].url)
        assertEquals(DiarizationModels.SEG_GHPROXY_URL, segMirrors[2].url)
        assertEquals(DiarizationModels.SEG_MODELSCOPE_URL, segMirrors[3].url)

        val embMirrors = DiarizationModels.embeddingCandidates()
        assertEquals(3, embMirrors.size)
        assertEquals(DiarizationModels.EMB_GITHUB_URL, embMirrors[0].url)
    }

    // ------------------------------------------------------------ SrtExport Regression

    @Test
    fun srtAndTxtPrefixSpeakerLabelOnlyWhenNonBlank() {
        val unlabeled = listOf(
            FinalLine("f1", 0.0, 2.5, "Bonjour.", "你好。", "", "Cohere", "fr", 100)
        )
        val labeled = listOf(
            FinalLine("f1", 0.0, 2.5, "Bonjour.", "你好。", "", "Cohere", "fr", 100, speakerLabel = "S1")
        )

        val expectedPlainSrt = "1\n00:00:00,000 --> 00:00:02,500\nBonjour.\n你好。\n\n"
        assertEquals(expectedPlainSrt, SrtExport.toSrt(unlabeled, bilingual = true))
        val expectedPlainTxt = "[00:00 - 00:02] Bonjour.  (Cohere · fr)\n    → 你好。\n"
        assertEquals(expectedPlainTxt, SrtExport.toTxt(unlabeled, bilingual = true))

        val expectedLabeledSrt = "1\n00:00:00,000 --> 00:00:02,500\n[S1] Bonjour.\n你好。\n\n"
        assertEquals(expectedLabeledSrt, SrtExport.toSrt(labeled, bilingual = true))
        val expectedLabeledTxt = "[00:00 - 00:02] [S1] Bonjour.  (Cohere · fr)\n    → 你好。\n"
        assertEquals(expectedLabeledTxt, SrtExport.toTxt(labeled, bilingual = true))
    }

    // ------------------------------------------------------------ AsrSettings & Helpers

    @Test
    fun settingsDiarizationRoundTripAndSanitization() {
        val defaults = AsrSettings()
        assertFalse(defaults.diarizationEnabled)
        assertEquals(0, defaults.diarizationNumClusters)
        assertEquals(0.5f, defaults.diarizationThreshold, 1e-6f)

        val custom = AsrSettings(
            diarizationEnabled = true,
            diarizationNumClusters = 3,
            diarizationThreshold = 0.65f
        )
        val decoded = AsrSettings.fromJson(custom.toJson())
        assertTrue(decoded.diarizationEnabled)
        assertEquals(3, decoded.diarizationNumClusters)
        assertEquals(0.65f, decoded.diarizationThreshold, 1e-4f)

        val legacy = """{"modelId":"canary-180m","threads":4}"""
        val fromLegacy = AsrSettings.fromJson(legacy)
        assertFalse(fromLegacy.diarizationEnabled)
        assertEquals(0, fromLegacy.diarizationNumClusters)
        assertEquals(0.5f, fromLegacy.diarizationThreshold, 1e-6f)

        assertEquals(0, AsrSettings(diarizationNumClusters = -3).sanitized().diarizationNumClusters)
        assertEquals(0, AsrSettings(diarizationNumClusters = 0).sanitized().diarizationNumClusters)
        assertEquals(2, AsrSettings(diarizationNumClusters = 1).sanitized().diarizationNumClusters)
        assertEquals(8, AsrSettings(diarizationNumClusters = 20).sanitized().diarizationNumClusters)

        assertEquals(0.2f, AsrSettings(diarizationThreshold = 0.05f).sanitized().diarizationThreshold, 1e-6f)
        assertEquals(0.9f, AsrSettings(diarizationThreshold = 1.5f).sanitized().diarizationThreshold, 1e-6f)
        assertEquals(0.5f, AsrSettings(diarizationThreshold = Float.NaN).sanitized().diarizationThreshold, 1e-6f)
    }

    @Test
    fun diarizerEngineHelpersAndChatAdapterHeaderFormatting() {
        assertEquals(-1, DiarizerEngine.effectiveNumClusters(0))
        assertEquals(-1, DiarizerEngine.effectiveNumClusters(-2))
        assertEquals(2, DiarizerEngine.effectiveNumClusters(1))
        assertEquals(4, DiarizerEngine.effectiveNumClusters(4))
        assertEquals(8, DiarizerEngine.effectiveNumClusters(12))

        assertEquals("10:30", ChatAdapter.formatHeader("10:30", null, null, ""))
        assertEquals("S1 · 10:30", ChatAdapter.formatHeader("10:30", null, null, "S1"))
        assertEquals("A · 中文 · S1 · 10:30", ChatAdapter.formatHeader("10:30", SpeakerSide.A, "zh", "S1"))
        assertEquals("10:30 · B · 法语 · S2", ChatAdapter.formatHeader("10:30", SpeakerSide.B, "fr", "S2"))
    }
}
