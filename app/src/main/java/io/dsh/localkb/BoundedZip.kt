package io.dsh.localkb

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Bound decompressed Office/EPUB input before parsing it into memory. */
object BoundedZip {
    private val checked = java.util.WeakHashMap<ZipFile,Boolean>()
    @Synchronized private fun validate(zip: ZipFile) {
        if (checked[zip]==true) return
        val items = zip.entries().toList()
        require(items.size <= 10000 && items.sumOf { it.size.coerceAtLeast(0) } <= 64L * 1024 * 1024) {
            "文档解压内容超过 64 MiB 或文件数上限"
        }
        checked[zip]=true
    }
    fun read(zip: ZipFile, entry: ZipEntry): ByteArray {
        validate(zip)
        val limit = 16 * 1024 * 1024
        require(entry.size in 0..limit.toLong()) { "文档单个 XML 超过 16 MiB" }
        return zip.getInputStream(entry).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16384)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size().toLong() + count <= limit) { "文档单个 XML 超过 16 MiB" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }
}
