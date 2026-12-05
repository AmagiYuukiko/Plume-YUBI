package com.yg.frenchasr.core

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * 纯 Kotlin 解压 .tar.bz2，剥掉顶层目录后落到目标目录。
 * 抽出来是为了能在 JVM 单测里直接验证（不需要 android Context）。
 */
object TarBz2 {

    fun extract(archive: File, destRoot: File, onEntry: ((String) -> Unit)? = null) {
        archive.inputStream().use { fin: InputStream ->
            BZip2CompressorInputStream(fin, true).use { bz ->
                TarArchiveInputStream(bz).use { tar ->
                    var entry = tar.nextEntry
                    while (entry != null) {
                        val name = entry.name.replace('\\', '/')
                        val rel = if (name.contains('/')) name.substring(name.indexOf('/') + 1) else ""
                        if (rel.isNotEmpty()) {
                            val out = File(destRoot, rel)
                            if (entry.isDirectory) {
                                out.mkdirs()
                            } else {
                                out.parentFile?.mkdirs()
                                FileOutputStream(out).use { fos -> tar.copyTo(fos, 512 * 1024) }
                            }
                        }
                        onEntry?.invoke(rel)
                        entry = tar.nextEntry
                    }
                }
            }
        }
    }
}
