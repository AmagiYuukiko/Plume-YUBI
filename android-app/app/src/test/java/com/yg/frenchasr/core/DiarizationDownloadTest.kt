package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 说话人分离下载计划的纯 JVM 测试（不碰 Android）。
 *
 * 关注四件事：
 *  1. 两步计划的结构、文件名与 `.tar.bz2` 标志（分段要解压、声纹不用）；
 *  2. 国内 / 海外两种镜像排序，自定义镜像永远第一且不重复；
 *  3. 跨步骤整体百分比的边界（0%、中间步、总字节未知、100%，以及不提前打满）；
 *  4. `cleanInstalled` 只清说话人分离的东西，绝不误删其他 ASR 模型目录。
 */
class DiarizationDownloadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val shaSeg = "0123456789abcdef".repeat(4)
    private val shaEmb = "fedcba9876543210".repeat(4)

    // ------------------------------------------------------------------ 计划结构

    @Test
    fun `plan has two ordered steps with correct files and flags`() {
        val plan = DiarizationDownload.buildPlan()

        assertEquals(2, plan.size)
        assertEquals(
            listOf(DiarizationAsset.SEGMENTATION, DiarizationAsset.EMBEDDING),
            plan.map { it.asset }
        )

        // 分段是 Pyannote 的 tar.bz2 压缩包，声纹是裸 onnx 文件
        assertEquals("sherpa-onnx-pyannote-segmentation-3-0.tar.bz2", plan[0].fileName)
        assertEquals(DiarizationModels.SEG_ARCHIVE, plan[0].fileName)
        assertEquals("3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx", plan[1].fileName)
        assertEquals(DiarizationModels.EMB_FILE, plan[1].fileName)

        assertTrue(plan[0].asset.isTarBz2)
        assertTrue(plan[0].needsExtract)
        assertFalse(plan[1].asset.isTarBz2)
        assertFalse(plan[1].needsExtract)

        // SHA 键、中文标签、体量与 45 MB 总量
        assertEquals("diarization-seg", plan[0].asset.shaKey)
        assertEquals("diarization-emb", plan[1].asset.shaKey)
        assertEquals("Pyannote 分段模型", plan[0].label)
        assertEquals("3D-Speaker 声纹模型", plan[1].label)
        assertEquals(7, plan[0].asset.approxMb)
        assertEquals(38, plan[1].asset.approxMb)
        assertEquals(DiarizationDownload.TOTAL_APPROX_MB, plan.sumOf { it.asset.approxMb })

        // 默认从 ModelDownloadSource.EXPECTED_SHA256 读取官方实测 64 位小写 hex 哈希
        assertEquals(ModelDownloadSource.expectedSha256("diarization-seg"), plan[0].expectedSha256)
        assertEquals(ModelDownloadSource.expectedSha256("diarization-emb"), plan[1].expectedSha256)
        assertEquals(64, plan[0].expectedSha256?.length)
        assertEquals(64, plan[1].expectedSha256?.length)

        // 每个资产都必须至少有一个可用源
        plan.forEach { assertTrue(it.candidates.isNotEmpty()) }
        assertEquals(DiarizationModels.SEG_MODELSCOPE_URL, plan[0].primaryCandidate?.url)
    }

    @Test
    fun `target dir and files land under models diarization`() {
        val root = tmp.newFolder("models")
        val plan = DiarizationDownload.buildPlan()
        val dir = DiarizationDownload.targetDir(root)

        assertEquals(File(root, "diarization"), dir)
        assertEquals("diarization", DiarizationDownload.DIR_NAME)
        assertEquals(File(dir, plan[0].fileName), DiarizationDownload.targetFile(root, plan[0]))
        assertEquals(
            File(dir, plan[1].fileName + ".part"),
            DiarizationDownload.partFile(root, plan[1])
        )
        assertTrue(DiarizationDownload.partFile(root, plan[1]).name.endsWith(".part"))
    }

    @Test
    fun `sha overrides win over manifest and blank disables`() {
        val plan = DiarizationDownload.buildPlan(
            sha256Overrides = mapOf(
                "diarization-seg" to "  ${shaSeg.uppercase()}  ",
                "diarization-emb" to "   "
            )
        )

        // 覆盖值 trim + 转小写
        assertEquals(shaSeg, plan[0].expectedSha256)
        // 安全加固：空白覆盖不再允许关闭校验，回落到清单内置值
        assertEquals(ModelDownloadSource.expectedSha256("diarization-emb"), plan[1].expectedSha256)

        // 只给其中一个资产覆盖时，另一个回落到清单内置值
        val onlySeg = DiarizationDownload.buildPlan(sha256Overrides = mapOf("diarization-seg" to shaSeg))
        assertEquals(shaSeg, onlySeg[0].expectedSha256)
        assertEquals(ModelDownloadSource.expectedSha256("diarization-emb"), onlySeg[1].expectedSha256)

        // 不相干的键不会串到别的资产上
        val unrelated = DiarizationDownload.buildPlan(sha256Overrides = mapOf("canary-180m" to "abc"))
        assertEquals(ModelDownloadSource.expectedSha256("diarization-seg"), unrelated[0].expectedSha256)
        assertEquals(ModelDownloadSource.expectedSha256("diarization-emb"), unrelated[1].expectedSha256)

        // 与单资产读取函数保持一致
        assertEquals(
            ModelDownloadSource.expectedSha256("diarization-emb", mapOf("diarization-emb" to shaEmb)),
            DiarizationDownload.buildPlan(sha256Overrides = mapOf("diarization-emb" to shaEmb))[1].expectedSha256
        )
    }

    // ------------------------------------------------------------------ 镜像排序

    @Test
    fun `china mirrors come before github by default`() {
        val plan = DiarizationDownload.buildPlan(preferChinaMirrors = true)

        val seg = plan[0].candidates
        assertEquals(3, seg.size)
        assertEquals(listOf("ModelScope 镜像", "国内加速镜像", "GitHub 直连"), seg.map { it.name })
        assertEquals(DiarizationModels.SEG_MODELSCOPE_URL, seg[0].url)
        assertEquals(DiarizationModels.SEG_GHPROXY_URL, seg[1].url)
        assertEquals(DiarizationModels.SEG_GITHUB_URL, seg[2].url)

        val emb = plan[1].candidates
        assertEquals(listOf("ModelScope 镜像", "国内加速镜像", "GitHub 直连"), emb.map { it.name })
        assertEquals(DiarizationModels.EMB_MODELSCOPE_URL, emb[0].url)
        assertEquals(DiarizationModels.EMB_GITHUB_URL, emb[2].url)

        // 国内镜像整体在 GitHub 直连之前
        plan.forEach { p ->
            val githubIndex = p.candidates.indexOfFirst { it.url.startsWith("https://github.com/") }
            val domesticIndex = p.candidates.indexOfFirst { it.name == "ModelScope 镜像" }
            assertTrue("ModelScope 应排在 GitHub 之前", domesticIndex in 0 until githubIndex)
        }
    }

    @Test
    fun `overseas keeps github direct first`() {
        val plan = DiarizationDownload.buildPlan(preferChinaMirrors = false)

        assertEquals(
            listOf("GitHub 直连", "国内加速镜像", "ModelScope 镜像"),
            plan[0].candidates.map { it.name }
        )
        assertEquals(DiarizationModels.SEG_GITHUB_URL, plan[0].candidates[0].url)
        assertEquals(DiarizationModels.EMB_GITHUB_URL, plan[1].candidates[0].url)
        assertEquals(3, plan[1].candidates.size)
    }

    @Test
    fun `custom mirror is always first and unique`() {
        val base = "https://mirror.example.com/diar"
        for (preferChina in listOf(true, false)) {
            val plan = DiarizationDownload.buildPlan(customMirrorBase = base, preferChinaMirrors = preferChina)
            val seg = plan[0].candidates

            assertEquals(4, seg.size)
            assertEquals("自定义镜像", seg[0].name)
            assertEquals("$base/${DiarizationModels.SEG_ARCHIVE}", seg[0].url)
            // 结尾不给 / 也要拼对（不能出现 //）
            assertFalse(seg[0].url.contains(".com//"))

            // 无重复 URL、无第二个「自定义镜像」
            assertEquals(seg.map { it.url }.toSet().size, seg.size)
            assertEquals(1, seg.count { it.name == "自定义镜像" })
            assertEquals("自定义镜像", plan[1].candidates[0].name)
        }

        // 已经带结尾 / 的写法与不带的一样
        val withSlash = DiarizationDownload.buildPlan(customMirrorBase = "$base/")
        val noSlash = DiarizationDownload.buildPlan(customMirrorBase = base)
        assertEquals(noSlash[0].candidates.map { it.url }, withSlash[0].candidates.map { it.url })

        // 自定义镜像与官方地址撞车时按 URL 去重，仍保留「自定义镜像」这个名字在首位
        val dedup = DiarizationDownload.buildPlan(
            customMirrorBase = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-segmentation-models/"
        )
        val dedupSeg = dedup[0].candidates
        assertEquals(3, dedupSeg.size)
        assertEquals("自定义镜像", dedupSeg[0].name)
        assertEquals(DiarizationModels.SEG_GITHUB_URL, dedupSeg[0].url)
        assertEquals(1, dedupSeg.count { it.url == DiarizationModels.SEG_GITHUB_URL })
        // GitHub 已被自定义镜像顶替，剩下的国内镜像照样排在最前
        assertEquals("ModelScope 镜像", dedupSeg[1].name)
    }

    @Test
    fun `blank custom mirror is ignored`() {
        for (base in listOf(null, "", "   ")) {
            val plan = DiarizationDownload.buildPlan(customMirrorBase = base)
            assertEquals(3, plan[0].candidates.size)
            assertTrue(plan[0].candidates.none { it.name == "自定义镜像" })
        }
    }

    // ------------------------------------------------------------------ 进度折算

    @Test
    fun `overall percent boundaries`() {
        // 0%：第一步刚开始 / 总字节为 0
        assertEquals(0, DiarizationDownload.computeOverallPercent(0, 2, 0, 1000))
        assertEquals(0, DiarizationDownload.computeOverallPercent(0, 2, 0, 0))

        // 中间步：第一步一半 = 25%，第二步一半 = 75%
        assertEquals(25, DiarizationDownload.computeOverallPercent(0, 2, 500, 1000))
        assertEquals(75, DiarizationDownload.computeOverallPercent(1, 2, 500, 1000))

        // 总字节未知：只按「已完成几步」折算
        assertEquals(50, DiarizationDownload.computeOverallPercent(1, 2, 0, 0))
        assertEquals(50, DiarizationDownload.computeOverallPercent(1, 2, 123, -1))

        // 100%：最后一步下满 / 步骤号越界
        assertEquals(100, DiarizationDownload.computeOverallPercent(1, 2, 1000, 1000))
        assertEquals(100, DiarizationDownload.computeOverallPercent(2, 2, 0, 0))

        // 不提前打满：99.9% 仍是 99
        assertEquals(99, DiarizationDownload.computeOverallPercent(1, 2, 999, 1000))

        // 越界与负数都被钳位
        assertEquals(50, DiarizationDownload.computeOverallPercent(0, 2, 5000, 1000))
        assertEquals(50, DiarizationDownload.computeOverallPercent(1, 2, -10, 1000))
        assertEquals(0, DiarizationDownload.computeOverallPercent(0, 0, 500, 1000))

        // 三步计划：第二步一半 = 50%
        assertEquals(50, DiarizationDownload.computeOverallPercent(1, 3, 50, 100))
        assertEquals(66, DiarizationDownload.computeOverallPercent(1, 3, 100, 100))
    }

    @Test
    fun `progressFor clamps step index and fills label`() {
        val plan = DiarizationDownload.buildPlan()

        val first = DiarizationDownload.progressFor(plan, 0, 350, 1000, "  下载中  ")
        assertEquals(0, first.stepIndex)
        assertEquals(2, first.totalSteps)
        assertEquals("Pyannote 分段模型", first.assetLabel)
        assertEquals(17, first.overallPercent)
        assertEquals("下载中", first.stage)
        assertEquals("第 1/2 步 · Pyannote 分段模型", first.stepText)
        assertEquals(35, first.stepPercent)

        // 步骤号越界钳到最后一步，字节为负归零
        val last = DiarizationDownload.progressFor(plan, 9, -5, 380, "校验中")
        assertEquals(1, last.stepIndex)
        assertEquals("3D-Speaker 声纹模型", last.assetLabel)
        assertEquals(0L, last.downloadedBytes)
        assertEquals(50, last.overallPercent)
        assertEquals("第 2/2 步 · 3D-Speaker 声纹模型", last.stepText)
    }

    // ------------------------------------------------------------------ 清理

    @Test
    fun `cleanInstalled removes diarization dir and root leftovers only`() {
        val models = tmp.newFolder("models")

        // 必须保留：其他 ASR 模型目录与离线翻译目录
        val whisper = File(models, "sherpa-onnx-whisper-turbo").apply { mkdirs() }
        File(whisper, "model.onnx").writeText("whisper")
        val onnx = File(models, "onnx/opus-fr-zh").apply { mkdirs() }
        File(onnx, "model.onnx").writeText("mt")
        val tokenizer = File(models, "sherpa-onnx-pyannote-not-really").apply { mkdirs() }

        // 必须清掉：新布局 diarization/
        val dia = File(models, "diarization").apply { mkdirs() }
        val diaSeg = File(dia, DiarizationModels.SEG_DIR).apply { mkdirs() }
        File(diaSeg, "model.onnx").writeText("seg")
        File(dia, DiarizationModels.EMB_FILE).writeText("emb")

        // 必须清掉：旧版根目录布局
        val rootSeg = File(models, DiarizationModels.SEG_DIR).apply { mkdirs() }
        File(rootSeg, "model.int8.onnx").writeText("seg-int8")
        val rootEmb = File(models, DiarizationModels.EMB_FILE).apply { writeText("emb-old") }

        // 必须清掉：下载残留（压缩包 + .part 半成品）
        File(models, DiarizationModels.SEG_ARCHIVE).writeText("tar")
        File(models, DiarizationModels.EMB_FILE + ".part").writeText("part")

        assertEquals(6, DiarizationDownload.installedTargets(models).size)
        assertTrue(DiarizationDownload.cleanInstalled(models))

        assertFalse(dia.exists())
        assertFalse(rootSeg.exists())
        assertFalse(rootEmb.exists())
        assertFalse(File(models, DiarizationModels.SEG_ARCHIVE).exists())
        assertFalse(File(models, DiarizationModels.EMB_FILE + ".part").exists())
        assertTrue(DiarizationDownload.installedTargets(models).none { it.exists() })

        // 其他模型一个都没少
        assertTrue(whisper.isDirectory)
        assertTrue(File(whisper, "model.onnx").isFile)
        assertTrue(onnx.isDirectory)
        assertTrue(File(onnx, "model.onnx").isFile)
        assertTrue(tokenizer.isDirectory)
    }

    @Test
    fun `cleanInstalled is idempotent and tolerates missing root`() {
        val models = tmp.newFolder("empty-models")
        // 什么都没有也算清理成功，且可以重复调用
        assertTrue(DiarizationDownload.cleanInstalled(models))
        assertTrue(DiarizationDownload.cleanInstalled(models))

        // 目录不存在（首次安装前）同样不能抛异常
        assertTrue(DiarizationDownload.cleanInstalled(File(models, "no-such-dir")))

        // 清完后再「安装」也能正常再清
        val dia = File(models, "diarization").apply { mkdirs() }
        File(dia, DiarizationModels.EMB_FILE).writeText("again")
        assertTrue(DiarizationDownload.cleanInstalled(models))
        assertFalse(dia.exists())
    }
}
