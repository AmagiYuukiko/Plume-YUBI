package com.yg.frenchasr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class YubiPackTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun buildStoredZip(outFile: File, files: Map<String, ByteArray>) {
        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            for ((path, data) in files) {
                val entry = ZipEntry(path).apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    compressedSize = data.size.toLong()
                    crc = CRC32().apply { update(data) }.value
                }
                zos.putNextEntry(entry)
                zos.write(data)
                zos.closeEntry()
            }
        }
    }

    private fun samplePackFiles(): LinkedHashMap<String, ByteArray> {
        val m = LinkedHashMap<String, ByteArray>()
        val canaryDir = ModelSpecs.CANARY.dirName
        m["$canaryDir/encoder.int8.onnx"] = "canary-enc".toByteArray()
        m["$canaryDir/decoder.int8.onnx"] = "canary-dec".toByteArray()
        m["$canaryDir/tokens.txt"] = "a\nb\n".toByteArray()

        // 同时放入 OPUS-MT 离线翻译（KV-cache 形态）
        for (stage in listOf("opus-fr-en", "opus-en-zh")) {
            m["onnx/$stage/encoder.int8.onnx"] = "mt-enc-$stage".toByteArray()
            m["onnx/$stage/decoder_init.int8.onnx"] = "mt-dec-init-$stage".toByteArray()
            m["onnx/$stage/decoder_past.int8.onnx"] = "mt-dec-past-$stage".toByteArray()
            m["onnx/$stage/spm_source.bin"] = "spm-src".toByteArray()
            m["onnx/$stage/spm_target.bin"] = "spm-tgt".toByteArray()
        }

        val checksums = m.entries.associate { (k, v) -> k to ModelDownloadSource.sha256Hex(v) }
        val manifest = MiniJson.stringify(
            mapOf(
                "formatVersion" to 1,
                "packId" to "cn-tier-a-light",
                "packName" to "A档·轻量省电包",
                "tier" to "A",
                "minRamGb" to 6,
                "recommendedRamGb" to 6,
                "commercialSafe" to true,
                "createdAt" to "2026-12-12",
                "description" to "Canary + OPUS",
                "entries" to listOf(
                    mapOf(
                        "kind" to "asr",
                        "id" to ModelSpecs.CANARY.id,
                        "label" to ModelSpecs.CANARY.label,
                        "rootDir" to canaryDir,
                        "unpackedMb" to 200,
                        "ramMb" to 480
                    ),
                    mapOf(
                        "kind" to "mt",
                        "id" to FreeTranslateParse.LOCAL_OPUS,
                        "label" to "OPUS-MT 法中翻译",
                        "rootDir" to "onnx",
                        "unpackedMb" to 282,
                        "ramMb" to 600
                    )
                ),
                "checksums" to checksums
            )
        )
        m[YubiPack.MANIFEST_NAME] = manifest.toByteArray(Charsets.UTF_8)
        return m
    }

    @Test
    fun inspectAndExtractValidYubiPackEvenWhenRenamedByWeChat() {
        // 模拟微信接收文件把扩展名改成 .yubipack.1
        val pack = tmp.newFile("A档_轻量省电包.yubipack.1")
        buildStoredZip(pack, samplePackFiles())

        val info = YubiPack.inspect(pack, "A档_轻量省电包.yubipack.1")
        assertTrue(info.error ?: "", info.ok)
        assertEquals(YubiPack.ArchiveKind.YUBIPACK_ZIP, info.archiveKind)
        assertEquals("A档·轻量省电包", info.packName)
        assertEquals(6, info.minRamGb)
        assertEquals(2, info.entries.size)

        val modelsRoot = tmp.newFolder("models")
        // 提前放一个其他翻译目录，验证导入 OPUS 不会误删它
        val nllbKeep = File(modelsRoot, "onnx/nllb-600m/keep.txt").apply {
            parentFile?.mkdirs()
            writeText("keep-me")
        }

        val res = YubiPack.extract(pack, modelsRoot)
        assertTrue(res.message, res.ok)
        assertEquals(listOf(ModelSpecs.CANARY.id), res.importedAsrIds)
        assertEquals(listOf(FreeTranslateParse.LOCAL_OPUS), res.importedMtIds)
        assertTrue(ModelSpecs.CANARY.resolve(modelsRoot) != null)
        assertTrue(File(modelsRoot, "onnx/opus-fr-en/encoder.int8.onnx").isFile)
        assertTrue(File(modelsRoot, "onnx/opus-en-zh/decoder_past.int8.onnx").isFile)
        assertTrue("不应误删同级 onnx/nllb-600m", nllbKeep.isFile)
    }

    @Test
    fun rejectsTamperedChecksumAndLeavesModelsUntouched() {
        val files = samplePackFiles()
        // 篡改一个权重字节但保留旧 checksum
        val key = "${ModelSpecs.CANARY.dirName}/encoder.int8.onnx"
        files[key] = "CORRUPTED-BYTES".toByteArray()

        val pack = tmp.newFile("broken.yubipack")
        buildStoredZip(pack, files)

        val modelsRoot = tmp.newFolder("models_broken")
        val res = YubiPack.extract(pack, modelsRoot)
        assertFalse(res.ok)
        assertTrue(res.message.contains("校验失败"))
        assertTrue("失败后不应留下残缺模型", ModelSpecs.CANARY.resolve(modelsRoot) == null)
    }

    @Test
    fun rejectsZipSlipPathTraversal() {
        assertFalse(YubiPack.isSafeRelativePath("../evil.onnx"))
        assertFalse(YubiPack.isSafeRelativePath("a/../../evil.onnx"))
        assertFalse(YubiPack.isSafeRelativePath("/etc/passwd"))
        assertTrue(YubiPack.isSafeRelativePath("onnx/opus-fr-en/encoder.int8.onnx"))

        val pack = tmp.newFile("slip.yubipack")
        buildStoredZip(pack, mapOf("../escape.txt" to "boom".toByteArray()))
        val info = YubiPack.inspect(pack)
        assertFalse(info.ok)
        assertTrue(info.error.orEmpty().contains("越界"))
    }

    @Test
    fun supportsRawZipWithoutManifest() {
        val rawFiles = linkedMapOf(
            "${ModelSpecs.WHISPER.dirName}/turbo-encoder.int8.onnx" to "enc".toByteArray(),
            "${ModelSpecs.WHISPER.dirName}/turbo-decoder.int8.onnx" to "dec".toByteArray(),
            "${ModelSpecs.WHISPER.dirName}/turbo-tokens.txt" to "tok".toByteArray()
        )
        val zip = tmp.newFile("whisper.zip")
        buildStoredZip(zip, rawFiles)

        val info = YubiPack.inspect(zip)
        assertTrue(info.ok)
        assertEquals(YubiPack.ArchiveKind.RAW_ZIP, info.archiveKind)
        assertEquals(listOf(ModelSpecs.WHISPER.id), info.entries.map { it.id })

        val modelsRoot = tmp.newFolder("models_raw")
        val res = YubiPack.extract(zip, modelsRoot)
        assertTrue(res.message, res.ok)
        assertEquals(listOf(ModelSpecs.WHISPER.id), res.importedAsrIds)
    }

    @Test
    fun missingDeclaredEntryFailsWithoutTouchingExistingModels() {
        val files = samplePackFiles()
        // 删掉 opus-en-zh 里一个必需文件并从 checksums 移除，模拟“半残套餐包”
        files.remove("onnx/opus-en-zh/encoder.int8.onnx")
        val reducedChecksums = files.entries
            .filter { it.key != YubiPack.MANIFEST_NAME }
            .associate { (k, v) -> k to ModelDownloadSource.sha256Hex(v) }
        val manifestObj = (MiniJson.parse(String(files[YubiPack.MANIFEST_NAME]!!, Charsets.UTF_8)) as Map<*, *>)
            .toMutableMap()
        manifestObj["checksums"] = reducedChecksums
        files[YubiPack.MANIFEST_NAME] = MiniJson.stringify(manifestObj).toByteArray(Charsets.UTF_8)

        val pack = tmp.newFile("half_broken.yubipack")
        buildStoredZip(pack, files)

        val modelsRoot = tmp.newFolder("models_preserve")
        val existingMarker = File(modelsRoot, "${ModelSpecs.CANARY.dirName}/existing.marker").apply {
            parentFile?.mkdirs()
            writeText("old-model-safe")
        }

        val res = YubiPack.extract(pack, modelsRoot)
        assertFalse(res.ok)
        assertTrue(res.message.contains("不完整"))
        assertTrue("半残包失败后绝不能破坏已有模型", existingMarker.isFile)
    }
}
