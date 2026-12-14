package com.yg.frenchasr.core

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.IOException

/**
 * 纯 Kotlin 解压 .tar.bz2，剥掉顶层目录后落到目标目录。
 * 抽出来是为了能在 JVM 单测里直接验证（不需要 android Context）。
 */
object TarBz2 {

    fun extract(archive: File, destRoot: File, onEntry: ((String) -> Unit)? = null) {
        destRoot.mkdirs()
        val root = destRoot.canonicalFile
        val created = ArrayList<File>()
        val seen = HashSet<String>()
        try {
            archive.inputStream().use { fin: InputStream ->
                BZip2CompressorInputStream(fin, true).use { bz ->
                    TarArchiveInputStream(bz).use { tar ->
                    var entry = tar.nextTarEntry
                    while (entry != null) {
                        val name = entry.name.replace('\\', '/')
                        val parts = name.split('/')
                        if (name.startsWith("/") || name.startsWith("~") || parts.any { it == ".." } || name.contains(":") ||
                            entry.isSymbolicLink || entry.isLink || entry.isBlockDevice || entry.isCharacterDevice || entry.isFIFO) {
                            throw IOException("安全拦截：tar 包含非法条目 $name")
                        }
                        val rel = if (name.contains('/')) name.substring(name.indexOf('/') + 1) else ""
                        if (rel.isNotEmpty()) {
                            val out = File(root, rel).canonicalFile
                            if (!out.path.startsWith(root.path + File.separator) || !seen.add(out.path))
                                throw IOException("安全拦截：重复或越界目标路径 $rel")
                            if (entry.isDirectory) out.mkdirs() else if (!entry.isFile) {
                                throw IOException("安全拦截：tar 包含特殊文件 $name")
                            } else {
                                out.parentFile?.mkdirs()
                                FileOutputStream(out).use { fos -> tar.copyTo(fos, 512 * 1024) }
                            }
                            created += out
                        }
                        onEntry?.invoke(rel)
                        entry = tar.nextTarEntry
                    }
                }
            }
            }
        } catch (t: Throwable) {
            created.asReversed().forEach { it.deleteRecursively() }
            throw t
        }
    }
}
