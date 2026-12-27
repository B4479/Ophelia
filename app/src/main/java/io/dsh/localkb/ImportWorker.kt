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
    companion object { private val slots = kotlinx.coroutines.sync.Semaphore(1) }
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val docId = inputData.getLong("docId", -1L)
        if (docId <= 0) return@withContext Result.failure()
        val db = Db(applicationContext)
        slots.acquire()
        try {
            val generation = inputData.getLong("generation",-1)
            val doc = db.transaction {
                if(db.importGeneration(docId)!=generation) null else db.docById(docId)
            } ?: return@withContext Result.success()
            val force = db.readableDatabase.rawQuery("SELECT ocr_page FROM library_doc WHERE id=?",arrayOf(docId.toString()))
                .use { if(it.moveToFirst()) it.getInt(0) else 0 }
            val previous=if(force==0) 0L else Library.edition(db,docId)?.replaces ?: 0L
            val src = doc.srcPath?.let { File(it) }
            if (src == null || !src.isFile) {
                db.importStatus(docId,generation,"failed","原件不存在，请重新选择")
                return@withContext Result.failure()
            }
            if (doc.status == "ready") return@withContext Result.success()
            var chars = doc.chars
            val job = kotlinx.coroutines.currentCoroutineContext()
            val indexedDoc = try {
                db.importStatus(docId, generation, "parsing")
                val embedder = runCatching { EmbedderHolder.get(applicationContext) }.getOrNull()
                var method = "原文"
                Extract.forEachPage(applicationContext,src,doc.kind,doc.pagesDone+1,
                    cancelled = { isStopped || !job.isActive },forceOcr=force,method={ method=it },
                    reuse={ page -> Library.unit(db,previous,page).takeUnless { it.second.startsWith("旧版") } }) { total,page,original ->
                    job.ensureActive()
                    val text=original.replace("\r","").replace(Regex("\n{3,}"),"\n\n").trim()
                    require(text.length<=300000) { "单页文字过多，请将文档分页" }
                    val offsets = mutableListOf<Int>()
                    var pos=0
                    val items = Chunker.split(text).map { chunk ->
                        job.ensureActive()
                        val start = text.indexOf(chunk,pos).coerceAtLeast(0)
                        offsets.add(start)
                        pos=start+maxOf(1,chunk.length-100)
                        Triple(page,chunk,embedder?.embed(chunk) ?: FloatArray(0))
                    }
                    job.ensureActive()
                    chars+=text.length
                    if (!db.commitImportPage(docId,generation,page,total,chars,items,text,method,offsets))
                        throw kotlinx.coroutines.CancellationException("导入已替换或文档已删除")
                }
                val target=db.transaction { sql ->
                    if(db.importGeneration(docId)!=generation) return@transaction null
                    val original=sql.rawQuery("SELECT original FROM index_rebuild WHERE stage=?",arrayOf(docId.toString()))
                        .use { if(it.moveToFirst()) it.getLong(0) else docId }
                    val complete = sql.rawQuery("""SELECT 1 FROM doc WHERE id=? AND pages=pages_done
                        AND pages=(SELECT COUNT(*) FROM source_unit WHERE doc_id=doc.id)
                        AND EXISTS(SELECT 1 FROM chunk WHERE doc_id=doc.id)""",arrayOf(docId.toString())).use { it.moveToFirst() }
                    if(chars>0) check(complete) { "页数不完整，请重建索引" }
                    sql.execSQL("UPDATE library_doc SET profile=? WHERE id=?",
                        arrayOf(if(embedder==null) "keyword" else Library.PROFILE,docId))
                    db.importStatus(docId,generation,if(chars>0) "ready" else "empty",
                        when { chars==0 -> "没有可读取的文字"; embedder==null -> "仅关键词检索，可重建"; else -> "" })
                    original
                }
                target.takeIf { embedder!=null && chars>0 }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                db.importStatus(docId, generation, "paused")
                throw cancelled
            } catch (error: Exception) {
                Log.e("ImportWorker", "import failed doc=$docId", error)
                val permanent = error is java.io.FileNotFoundException ||
                    error is java.util.zip.ZipException || error is IllegalArgumentException
                db.importStatus(docId, generation, if (permanent || runAttemptCount >= 3) "failed" else "paused",error.message ?: "解析失败")
                return@withContext if (permanent || runAttemptCount >= 3) Result.failure() else Result.retry()
            }
            // Optional acceleration runs only after the document is committed. A
            // cancellation here must never mark a completed import as paused.
            if(indexedDoc!=null)
                VectorBlocks.prepare(db,indexedDoc) { job.isActive && !isStopped && !DataBackup.busy }
            Result.success()
        } finally { db.close(); slots.release() }
    }
}

/** A manual resume must not keep the document screen open for a large library. */
class SearchIndexWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params) {
    override suspend fun doWork():Result=withContext(Dispatchers.IO) {
        val kb=inputData.getLong("kb",-1L)
        if(kb<=0) return@withContext Result.failure()
        if(DataBackup.busy) return@withContext Result.retry()
        val job=kotlinx.coroutines.currentCoroutineContext()
        val db=Db(applicationContext)
        try {
            VectorBlocks.prepare(db,kb=kb) { job.isActive && !isStopped && !DataBackup.busy }
            if(DataBackup.busy) Result.retry() else Result.success()
        } finally { db.close() }
    }
}

object ImportQueue {

    fun setAcceleration(context:Context,db:Db,kb:Long,enabled:Boolean) {
        val manager=WorkManager.getInstance(context)
        val name="search_index_$kb"
        VectorBlocks.setEnabled(db,kb,enabled)
        if(enabled) {
            val request=OneTimeWorkRequestBuilder<SearchIndexWorker>().setInputData(workDataOf("kb" to kb)).build()
            manager.enqueueUniqueWork(name,ExistingWorkPolicy.KEEP,request)
        } else manager.cancelUniqueWork(name)
    }

    fun digest(input: java.io.InputStream, output: java.io.OutputStream?=null): String {
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        val buffer=ByteArray(65536)
        while(true) {
            val n=input.read(buffer)
            if(n<0) break
            hash.update(buffer,0,n)
            output?.write(buffer,0,n)
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    fun enqueue(context: Context, db: Db, kbId: Long, uri: Uri, displayName: String,
                replaces: Long=0, recover: Long=0, ocr: Int=0, expected: String?=null): Long {
        if(recover!=0L && db.docById(recover)?.status=="ready") {
            return relink(context,db,kbId,recover,uri)
        }
        val kind=Extract.kindOf(displayName)
        require(kind!="unknown")
        val dir=File(context.filesDir,"docs").apply { mkdirs() }
        val ext=displayName.substringAfterLast('.').lowercase()
        val dest=File(dir,"source_${java.util.UUID.randomUUID()}.$ext")
        val tmp=File(dir,dest.name+".part")
        val id=db.transaction {
            require(db.listKbs().any { it.id==kbId })
            val id = if(recover!=0L) {
                val old=requireNotNull(db.docById(recover))
                check(old.kbId==kbId && old.status!="ready" && old.kind==kind)
                db.resetImport(recover)
                recover
            } else db.addDoc(kbId,displayName,kind)
            db.setDocStatus(id,"copying")
            id
        }
        val generation=requireNotNull(db.importGeneration(id))
        try {
            val sha = requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                tmp.outputStream().use { digest(input,it) }
            }
            check(expected==null || sha==expected) { "原件已变化，请重新选择" }
            db.transaction { sql ->
                check(db.importGeneration(id)==generation)
                val prior = Library.editions(db,kbId)
                val old=prior[replaces]
                if(replaces!=0L) requireNotNull(old)
                if(replaces==0L && prior.values.any { it.id!=id && it.fingerprint==sha }) {
                    if(recover==0L) sql.delete("doc","id=?",arrayOf(id.toString()))
                    else db.importStatus(id,generation,"failed","同库已有此原件")
                    return@transaction
                }
                check(tmp.renameTo(dest)) { "无法保存原件" }
                val version=old?.let { ((it.version.toIntOrNull() ?: 1)+1).toString() } ?: "1"
                sql.execSQL("UPDATE library_doc SET digest=?,version=?,tags=?,replaces=?,ocr_page=? WHERE id=?",
                    arrayOf(sha,version,old?.tags.orEmpty(),replaces,ocr,id))
                db.setDocSource(id,dest.absolutePath)
            }
            if(!dest.exists()) return 0
            enqueueWork(context,id,generation,true)
            return id
        } catch(e: Throwable) {
            db.importStatus(id,generation,"failed",e.message ?: "复制失败，请重新选择")
            throw e
        } finally { tmp.delete() }
    }

    private fun enqueueWork(context: Context,id: Long,generation: Long,replace: Boolean) {
        val req=OneTimeWorkRequestBuilder<ImportWorker>()
            .setInputData(workDataOf("docId" to id,"generation" to generation))
            .addTag("import").addTag("indexed22").build()
        WorkManager.getInstance(context).enqueueUniqueWork("import_$id",
            if(replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,req)
    }

    fun relink(context:Context,db:Db,kb:Long,id:Long,uri:Uri):Long {
        val doc=requireNotNull(db.docById(id))
        check(doc.kbId==kb && doc.status=="ready" && doc.srcPath?.let { File(it).isFile }!=true)
        val hash=Library.edition(db,id)?.fingerprint.orEmpty()
        check(hash.isNotEmpty()) { "旧记录没有原件摘要，无法验证。请按新版本导入。" }
        val folder=File(context.filesDir,"docs").apply { mkdirs() }
        val suffix=doc.name.substringAfterLast('.',"txt").filter(Char::isLetterOrDigit).take(12)
        val file=File(folder,"source_${java.util.UUID.randomUUID()}.$suffix")
        try {
            val actual=requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                file.outputStream().use { digest(input,it) }
            }
            check(hash==actual) { "文件内容不同，请选择原件或从导入文件新增版本" }
            db.transaction { sql ->
                check(db.docById(id)==doc && Library.edition(db,id)?.fingerprint==hash)
                sql.execSQL("UPDATE doc SET src_path=? WHERE id=?",arrayOf(file.absolutePath,id))
            }
            return id
        } catch(e:Throwable) { file.delete();throw e }
    }

    fun retry(context: Context,db: Db,doc: DocItem,ocr: Int=0) {
        val file=doc.srcPath?.let { File(it) }
        check(file?.isFile==true) { "请重新选择文件" }
        if(doc.status=="ready") {
            val stage=Rebuild.begin(db,doc,ocr)
            val gen=requireNotNull(db.importGeneration(stage))
            try { enqueueWork(context,stage,gen,false) }
            catch(t:Throwable) { db.importStatus(stage,gen,"failed","无法安排后台任务");throw t }
        } else {
            val gen=db.transaction { db.resetImport(doc.id); requireNotNull(db.importGeneration(doc.id)) }
            enqueueWork(context,doc.id,gen,true)
        }
    }

    fun resumeAll(context: Context,db: Db) {
        val work=WorkManager.getInstance(context)
        db.writableDatabase.execSQL("""UPDATE doc SET status='failed' WHERE status='copying'
            OR (src_path IS NULL AND status IN ('queued','parsing','embedding','paused'))""")
        Library.drain(db)
        Library.cleanMedia(db)
        val known=db.readableDatabase.rawQuery("SELECT src_path FROM doc WHERE src_path IS NOT NULL",null)
            .use { buildSet { while(it.moveToNext()) add(it.getString(0)) } }
        File(context.filesDir,"docs").listFiles()?.filter {
            (it.name.startsWith("source_") || it.name.startsWith("tmp_")) && it.absolutePath !in known &&
                it.lastModified()<System.currentTimeMillis()-3600000
        }?.forEach { it.delete() }
        for (d in db.pendingDocs()) {
            val gen=db.importGeneration(d.id) ?: continue
            if(work.getWorkInfosForUniqueWork("import_${d.id}").get().any { !it.state.isFinished && "indexed22" in it.tags }) continue
            enqueueWork(context,d.id,gen,true)
        }
        Hybrid.prepare(db)
        VectorBlocks.prepare(db) { !DataBackup.busy }
        db.listKbs().forEach { kb ->
            for (e in Library.editions(db,kb.id).values.filter { it.fingerprint.isEmpty() }) {
                val f=db.docById(e.id)?.srcPath?.let { File(it) } ?: continue
                if(f.isFile) runCatching {
                    val sha=f.inputStream().use { digest(it) }
                    db.writableDatabase.execSQL("UPDATE library_doc SET digest=? WHERE id=? AND digest=''",arrayOf(sha,e.id))
                }
            }
        }
    }

    fun cancelAllForKb(context: Context,db: Db,kbId: Long) {
        db.listDocs(kbId).forEach {
            cancel(context,it.id)
            Rebuild.stage(db.readableDatabase,it.id)?.let { id -> cancel(context,id) }
        }
    }
    private fun cancel(context: Context,id: Long) {
        WorkManager.getInstance(context).cancelUniqueWork("import_$id")
    }
    fun deleteDoc(context: Context,db: Db,doc: DocItem) {
        cancel(context,doc.id)
        Rebuild.stage(db.readableDatabase,doc.id)?.let { cancel(context,it) }
        db.deleteDoc(doc.id)
    }
}
