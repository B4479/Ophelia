package io.dsh.localkb

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 后台导入：页级检查点，进程被杀后从 pages_done 继续，不从头再来。
 * 输入：docId（doc 表里必须已有 src_path 与 pages_done）。
 */
class ImportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val docId = inputData.getLong("docId", -1L)
        if (docId <= 0) return@withContext Result.failure()
        val db = Db(applicationContext)
        try {
            val doc = db.docById(docId) ?: return@withContext Result.failure()
            val generation = db.importGeneration(docId) ?: return@withContext Result.failure()
            val src = doc.srcPath?.let { File(it) }
            if (src == null || !src.isFile) {
                db.importStatus(docId, generation, "failed")
                return@withContext Result.failure()
            }
            if (doc.status == "ready") return@withContext Result.success()
            var chars = doc.chars
            val job = kotlinx.coroutines.currentCoroutineContext()
            try {
                db.importStatus(docId, generation, "parsing")
                val embedder = EmbedderHolder.get(applicationContext)
                Extract.forEachPage(applicationContext, src, doc.kind, doc.pagesDone + 1,
                    cancelled = { isStopped || !job.isActive }) { total, page, text ->
                    job.ensureActive()
                    val items = Chunker.split(text).map { chunk ->
                        job.ensureActive()
                        Triple(page, chunk, embedder.embed(chunk))
                    }
                    val newChars = chars + text.length
                    job.ensureActive()
                    if (!db.commitImportPage(docId, generation, page, total, newChars, items))
                        throw kotlinx.coroutines.CancellationException("导入已替换或文档已删除")
                    chars = newChars
                }
                db.importStatus(docId, generation, if (chars > 0) "ready" else "empty")
                Hybrid.invalidate(doc.kbId)
                Result.success()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                db.importStatus(docId, generation, "paused")
                throw cancelled
            } catch (error: Exception) {
                Log.e("ImportWorker", "import failed doc=$docId", error)
                val permanent = error is java.io.FileNotFoundException ||
                    error is java.util.zip.ZipException || error is IllegalArgumentException
                db.importStatus(docId, generation, if (permanent || runAttemptCount >= 3) "failed" else "paused")
                if (permanent || runAttemptCount >= 3) Result.failure() else Result.retry()
            }
        } finally { db.close() }
    }
}

object ImportQueue {

    /** 入队：复制原件到私有目录，插 doc 行，再交给 WorkManager。 */
    fun enqueue(context: Context, db: Db, kbId: Long, uri: Uri, displayName: String): Long {
        val kind = Extract.kindOf(displayName)
        val ext = displayName.substringAfterLast('.', "bin").lowercase().take(8)
        val dir = File(context.filesDir, "docs")
        if (!dir.exists()) dir.mkdirs()
        // P2-4：先复制到临时文件，成功后才建 doc 行，避免幽灵文档
        val tmp = File(dir, "tmp_${System.currentTimeMillis()}.$ext")
        try {
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "无法读取文件" }
                tmp.outputStream().use { out -> input.copyTo(out) }
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
        val docId = db.addDoc(kbId, displayName, kind)
        val dest = File(dir, "doc_$docId.$ext")
        if (!tmp.renameTo(dest)) {
            runCatching { tmp.delete() }
            db.deleteDocRow(docId)
            error("临时文件重命名失败")
        }
        db.setDocSource(docId, dest.absolutePath)
        enqueueWork(context, docId)
        return docId
    }

    fun enqueueWork(context: Context, docId: Long, replace: Boolean = false) {
        val req = OneTimeWorkRequestBuilder<ImportWorker>()
            .setInputData(workDataOf("docId" to docId))
            .addTag("import")
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork("import_$docId", if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, req)
    }

    /** 重试失败的导入：清掉半成品片段，重置进度后重新排队（原件仍在私有目录）。 */
    fun retry(context: Context, db: Db, doc: DocItem): Boolean {
        val src = doc.srcPath?.let { File(it) }
        if (src == null || !src.isFile) return false
        db.resetImport(doc.id)
        Hybrid.invalidate(doc.kbId)
        enqueueWork(context, doc.id, replace = true)
        return true
    }

    /** 启动时恢复所有未完成的导入。 */
    fun resumeAll(context: Context, db: Db) {
        val work = WorkManager.getInstance(context)
        for (d in db.pendingDocs()) {
            if (work.getWorkInfosForUniqueWork("import_${d.id}").get().any { !it.state.isFinished }) continue
            enqueueWork(context, d.id)
        }
    }

    /** 删除知识库前取消该库全部导入任务。 */
    fun cancelAllForKb(context: Context, db: Db, kbId: Long) {
        db.listDocs(kbId).forEach { d ->
            runCatching {
                WorkManager.getInstance(context).cancelUniqueWork("import_${d.id}")
            }
        }
    }

    fun cancel(context: Context, docId: Long) {
        WorkManager.getInstance(context).cancelUniqueWork("import_$docId")
    }

    fun deleteDoc(context: Context, db: Db, doc: DocItem) {
        cancel(context, doc.id)
        doc.srcPath?.let { runCatching { File(it).delete() } }
        db.deleteDoc(doc.id)
    }
}
