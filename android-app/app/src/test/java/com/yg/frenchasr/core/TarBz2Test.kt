package com.yg.frenchasr.core

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** .tar.bz2 解压（App 内模型安装依赖它） */
class TarBz2Test {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun extractsAndStripsTopLevelDir() {
        val archive = File(tmp.root, "m.tar.bz2")
        val payload = mapOf(
            "sherpa-onnx-test-model/" to null,
            "sherpa-onnx-test-model/encoder.int8.onnx" to "encoder-bytes",
            "sherpa-onnx-test-model/tokenizer/vocab.json" to "{\"a\":1}"
        )
        BZip2CompressorOutputStream(archive.outputStream().buffered()).use { bz ->
            TarArchiveOutputStream(bz).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                for ((name, content) in payload) {
                    val e = TarArchiveEntry(if (content == null) "$name" else "$name")
                    if (content == null) {
                        e.mode = 0b111_101_101
                    } else {
                        val bytes = content.toByteArray()
                        e.size = bytes.size.toLong()
                    }
                    tar.putArchiveEntry(e)
                    if (content != null) tar.write(content.toByteArray())
                    tar.closeArchiveEntry()
                }
            }
        }

        val dest = File(tmp.root, "models").apply { mkdirs() }
        val seen = ArrayList<String>()
        TarBz2.extract(archive, dest) { seen.add(it) }

        assertEquals("encoder-bytes", File(dest, "encoder.int8.onnx").readText())
        assertEquals("{\"a\":1}", File(dest, "tokenizer/vocab.json").readText())
        assertTrue(seen.contains("encoder.int8.onnx"))
        assertTrue(!File(dest, "sherpa-onnx-test-model").exists() || File(dest, "sherpa-onnx-test-model").isDirectory)
    }
}
