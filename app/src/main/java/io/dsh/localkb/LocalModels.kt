package io.dsh.localkb

import android.content.Context
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 端侧模型清单与下载。模型放在应用私有目录，随应用"安装"，不进 APK。
 */
object LocalModels {

    data class Spec(
        val id: String,
        val name: String,
        val fileName: String,
        val sizeLabel: String,
        val note: String,
        val url: String,
        val sizeBytes: Long = 0L,
        val sha256: String? = null,
    )

    fun dir(context: Context): File {
        val d = File(context.filesDir, "models")
        if (!d.exists()) d.mkdirs()
        return d
    }

    fun file(context: Context, spec: Spec): File = File(dir(context), spec.fileName)

    /** 下载到 .part，完成后改名；支持断点续传（Range）。 */
    @Synchronized
    fun download(
        context: Context,
        spec: Spec,
        canceller: StreamCanceller? = null,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): Result<File> = runCatching {
        if (canceller?.cancelled == true) throw java.util.concurrent.CancellationException()
        val dest = file(context, spec)
        val part = File(dest.parentFile, dest.name + ".part")
        if(dest.isFile && spec.sizeBytes>0 && dest.length()==spec.sizeBytes && !spec.sha256.isNullOrBlank() &&
            Catalog.sha256(dest).equals(spec.sha256,true)) {
            onProgress(dest.length(),dest.length())
            return@runCatching dest
        }
        val need=(spec.sizeBytes-part.length()).coerceAtLeast(0)
        if(need>0) check(android.os.StatFs(dir(context).absolutePath).availableBytes.let { it==0L || it>=need }) {
            "空间不足，还需 ${(need+1048575)/1048576} MiB"
        }

        val client = AppNetwork.client()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        val start = if (part.exists()) part.length() else 0L
        if(start==0L || start!=spec.sizeBytes || spec.sha256.isNullOrBlank()) {
        val req = Request.Builder()
            .url(spec.url)
            .apply { if (start > 0) addHeader("Range", "bytes=$start-") }
            .get()
            .build()

        val call = client.newCall(req)
        canceller?.call = call
        call.execute().use { resp ->
            if(resp.code==416 && start>0) {
                val total=resp.header("Content-Range")?.substringAfterLast("/")?.toLongOrNull()
                if(total==null || total!=start || spec.sha256.isNullOrBlank()) {
                    resp.close()
                    val retry=client.newCall(Request.Builder().url(spec.url).get().build())
                    canceller?.call=retry
                    retry.execute().use { fresh ->
                        check(fresh.code==200) { "无法重新下载，HTTP ${fresh.code}" }
                        writeBody(fresh,part,0,canceller,onProgress)
                    }
                }
            } else {
            if (!resp.isSuccessful) error("HTTP ${resp.code}")

            // 断点续传必须拿到 206，且 Content-Range 起点与本地长度一致；否则从头重下
            val resuming = start > 0 && resp.code == 206 &&
                (resp.header("Content-Range")?.substringAfter("bytes ")?.substringBefore("-")?.trim()?.toLongOrNull() == start)

            if (start > 0 && !resuming && resp.code!=200) {
                part.delete()
                error("服务器返回了非预期范围，请重试")
            } else {
                writeBody(resp, part, if (resuming) start else 0L, canceller, onProgress)
            }
            }
        }
        }
        if (canceller?.cancelled == true) throw java.util.concurrent.CancellationException()
        if (spec.sizeBytes > 0 && part.length() != spec.sizeBytes) error("下载长度不符")
        if (!spec.sha256.isNullOrBlank()) {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            part.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(spec.sha256, ignoreCase = true)) { part.delete(); error("模型校验失败") }
        }
        if (canceller?.cancelled == true) throw java.util.concurrent.CancellationException()
        java.nio.file.Files.move(part.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        dest
    }

    /** 把响应体写入文件；已有内容时追加。 */
    private fun writeBody(
        resp: okhttp3.Response,
        part: File,
        start: Long,
        canceller: StreamCanceller?,
        onProgress: (Long, Long) -> Unit,
    ) {
        if (resp.code == 206) {
            val offset = resp.header("Content-Range")?.substringAfter("bytes ")?.substringBefore("-")?.toLongOrNull()
            require(offset == start) { "服务器返回范围不匹配" }
        }
        val body = resp.body ?: error("空响应")
        val len = body.contentLength()
        val total = if (len >= 0) start + len else -1L
        var done = start
        body.byteStream().use { input ->
            java.io.FileOutputStream(part, start > 0).use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    if (canceller?.cancelled == true) throw java.util.concurrent.CancellationException()
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    done += n
                    onProgress(done, if (total > 0) total else done)
                }
            }
        }
        if (total >= 0 && done != total) error("下载响应未完整接收")
    }
}
