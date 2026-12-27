package io.dsh.localkb

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import java.io.*
import java.nio.file.Files
import java.util.UUID

/** 只接受本应用当前架构的表、列与文件目录。备份内不包含可执行的 SQL。 */
object DataBackup {
    private val legacyTables = listOf("setting", "cloud_model", "model_source", "kb", "doc", "chunk",
        "character", "lorebook", "lore_entry", "chat", "chat_lore", "message", "turn_memory", "chat_summary")
    private val tables = legacyTables + listOf("library_doc","source_unit","project_note")
    @Volatile var busy = false
        private set
    private const val FORMAT = "ophelia-tables-3"
    private fun insert(sql: SQLiteDatabase, name: String, row: ContentValues) {
        if (name=="library_doc") sql.replaceOrThrow(name,null,row) else sql.insertOrThrow(name,null,row)
    }
    private val roots = listOf("docs", "attachments", "avatars", "backgrounds", "voices", "ambience")
    private const val MARKER = "backup_restore_id"
    private val excluded = setOf("llm_key", "vision_key", MARKER, "credentials_encrypted_v1")
    private const val MAX_VALUE = 8 * 1024 * 1024
    private const val OLD = ".restore-old"
    private val lock = Any()
    private val cleaned = java.util.concurrent.atomic.AtomicBoolean()

    // 上次在预览期间进程被终止时，清除私有暂存副本。每个进程只执行一次。
    fun clearAbandonedPreviews(context: Context) {
        if (!cleaned.compareAndSet(false, true)) return
        context.noBackupFilesDir.listFiles()?.filter { it.isDirectory && it.name.startsWith("ophelia-preview-") }
            ?.forEach { it.deleteRecursively() }
        context.noBackupFilesDir.listFiles()?.filter {
            it.isDirectory && it.name.startsWith("voice-import-") && it.lastModified() < System.currentTimeMillis() - 86_400_000L
        }?.forEach { it.deleteRecursively() }
        context.filesDir.listFiles()?.filter { it.isDirectory && it.name.startsWith(".restore-done-") }
            ?.forEach { it.deleteRecursively() }
    }

    class Preview internal constructor(internal val dir: File, val chats: Long, val messages: Long,
        val documents: Long, val books: Long, val files: Int, val bytes: Long, val missing: Int) : Closeable {
        override fun close() { dir.deleteRecursively() }
    }

    private fun columns(db: SQLiteDatabase, table: String) =
        db.rawQuery("SELECT * FROM $table LIMIT 0", null).use { it.columnNames.toList() }

    private fun checkIdle(db: SQLiteDatabase) {
        check(DatabaseUtils.longForQuery(db,
            "SELECT count(*) FROM doc WHERE status='copying' OR status IN ('parsing','embedding','queued','paused') AND src_path IS NOT NULL", null) == 0L) {
            "请等待资料导入结束后再操作"
        }
    }

    private fun rows(db: SQLiteDatabase, table: String, block: (ContentValues) -> Unit) {
        db.rawQuery("SELECT * FROM $table ORDER BY rowid", null).use { c ->
            while (c.moveToNext()) {
                val row = ContentValues()
                for ((i, name) in c.columnNames.withIndex()) when (c.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> row.putNull(name)
                    Cursor.FIELD_TYPE_INTEGER -> row.put(name, c.getLong(i))
                    Cursor.FIELD_TYPE_FLOAT -> row.put(name, c.getDouble(i))
                    Cursor.FIELD_TYPE_BLOB -> row.put(name, c.getBlob(i))
                    else -> row.put(name, c.getString(i))
                }
                if (table == "setting" && row.getAsString("k") in excluded) continue
                if(table=="setting" && row.getAsString("k").startsWith("allowed_cloud_")) continue
                if (table == "cloud_model") row.put("api_key", "")
                block(row)
            }
        }
    }

    private fun DataOutputStream.bytes(value: ByteArray) {
        require(value.size <= MAX_VALUE) { "单条数据超出备份限制" }
        writeInt(value.size)
        write(value)
    }

    private fun DataInputStream.bytes(): ByteArray {
        val n = readInt()
        require(n in 0..MAX_VALUE)
        return ByteArray(n).also { readFully(it) }
    }

    private fun copyExactly(input: InputStream, output: OutputStream, length: Long, buffer: ByteArray) {
        var left = length
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (n <= 0) throw EOFException()
            output.write(buffer, 0, n)
            left -= n
        }
    }

    private fun validatePath(path: String) {
        val parts = path.split('/')
        require(path.length <= 1024 && parts.size in 2..10 && parts.first() in roots &&
            parts.all { it.isNotBlank() && it != ".." && it != "." && '\\' !in it && 0.toChar() !in it })
    }

    private fun mapFiles(table: String, row: ContentValues, convert: (String, String) -> String) {
        fun field(key: String, root: String) {
            val old = row.getAsString(key)
            if (!old.isNullOrBlank()) row.put(key, convert(old, root))
        }
        when (table) {
            "doc" -> field("src_path", "docs")
            "chat" -> { field("assistant_avatar", "avatars"); field("bg_path", "backgrounds") }
            "character" -> field("avatar", "avatars")
            "setting" -> if (row.getAsString("k") == ProfileStore.KEY_AVATAR) field("v", "avatars")
            "message" -> row.getAsString("attachments")?.takeIf { it.isNotBlank() }?.let { json ->
                val array = JSONArray(json)
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    val old = item.optString("path")
                    if (old.isNotBlank()) item.put("path", convert(old, "attachments"))
                }
                row.put("attachments", array.toString())
            }
        }
    }

    fun export(context: Context, db: Db, password: CharArray, out: OutputStream,
               vectors:Boolean=true, progress: (String)->Unit = {}): Int = synchronized(lock) {
        busy = true
        try {
        val sql = db.writableDatabase
        val base = context.filesDir.canonicalFile
        val references = linkedSetOf<String>()
        BackupStream.write(out, password) { data ->
            data.writeUTF(FORMAT)
            sql.beginTransaction()
            try {
                checkIdle(sql)
                for (table in tables) {
                    progress("正在导出数据表 $table")
                    val fields = columns(sql, table)
                    data.writeUTF(table)
                    data.writeInt(fields.size)
                    fields.forEach { data.writeUTF(it) }
                    rows(sql, table) { row ->
                    if (!vectors && table=="chunk") row.put("emb",ByteArray(0))
                    if (!vectors && table=="library_doc") {
                        row.put("profile","keyword")
                        row.put("problem","轻量备份 · 仅关键词，可从原件重建向量")
                    }
                        mapFiles(table, row) { path, root ->
                            val relative = root + "/" + File(path).name
                            validatePath(relative)
                            references.add(relative)
                            relative
                        }
                        data.writeBoolean(true)
                        for (name in fields) when (val value = row.get(name)) {
                            null -> data.writeByte(0)
                            is Long -> { data.writeByte(1); data.writeLong(value) }
                            is Double -> { data.writeByte(2); data.writeDouble(value) }
                            is ByteArray -> { data.writeByte(3); data.bytes(value) }
                            is String -> { data.writeByte(4); data.bytes(value.toByteArray()) }
                            else -> error("不支持的字段类型")
                        }
                    }
                    data.writeBoolean(false)
                }
                sql.setTransactionSuccessful()
            } finally { sql.endTransaction() }
            val required = references.sumOf { File(base,it).length() }
            progress("原件约 ${required/1024} KB，正在复制…")
                val buffer = ByteArray(65536)
                for (root in roots) {
                    val folder = File(base, root)
                    if (!folder.isDirectory) continue
                    for (file in folder.walkTopDown().onEnter { it.canonicalFile == it }) {
                        if (!file.isFile || file.canonicalFile != file) continue
                        val path = file.relativeTo(base).invariantSeparatorsPath
                        if (root != "voices" && root != "ambience" && path !in references) continue
                        validatePath(path)
                        data.writeUTF(path)
                    progress("正在备份 $path")
                    references.remove(path)
                        val length = file.length()
                        data.writeLong(length)
                        file.inputStream().use { copyExactly(it, data, length, buffer) }
                    }
                }
                data.writeUTF("")
        }
        references.size
        } finally { busy = false }
    }

    private fun readTables(data: DataInputStream, stage: SQLiteDatabase, base: File, references: MutableSet<String>) {
        val first = data.readUTF()
        val legacy = first == "setting"
        require(legacy || first=="ophelia-tables-2" || first == FORMAT) { "不支持的备份版本" }
        for (table in if(legacy) legacyTables else tables) {
            if (!legacy || table != "setting") require(data.readUTF()==table)
            val expected = columns(stage,table).filterNot {
                (first!=FORMAT && table=="message" && it=="device_only") ||
                legacy && ((table=="message" && it in setOf("state","scope_key")) ||
                    (table=="chunk" && it=="position"))
            }
            require(data.readInt() == expected.size)
            val fields = List(expected.size) { data.readUTF() }
            require(fields.toSet() == expected.toSet())
            while (data.readBoolean()) {
                val row = ContentValues()
                for (name in fields) when (data.readUnsignedByte()) {
                    0 -> row.putNull(name)
                    1 -> row.put(name, data.readLong())
                    2 -> row.put(name, data.readDouble())
                    3 -> row.put(name, data.bytes())
                    4 -> row.put(name, String(data.bytes(), Charsets.UTF_8))
                    else -> error("未知的数据类型")
                }
                if(table=="setting") {
                    val key=row.getAsString("k")
                    require(key !in excluded && !key.startsWith("allowed_cloud_"))
                }
                if(table=="message" && first==FORMAT) require(row.getAsInteger("device_only") in 0..1)
                if (table == "cloud_model") require(row.getAsString("api_key") == "")
                mapFiles(table, row) { path, root ->
                    validatePath(path)
                    require(path == root + "/" + File(path).name)
                    references.add(path)
                    File(base, path).absolutePath
                }
                insert(stage,table,row)
            }
        }
        if (legacy) Library.upgradeLegacy(stage)
        require(!stage.rawQuery("""SELECT 1 FROM chunk c LEFT JOIN doc d ON c.doc_id=d.id
            WHERE d.id IS NULL OR c.kb_id<>d.kb_id LIMIT 1""",null).use { it.moveToFirst() })
    }

    fun preview(context: Context, db: Db, password: CharArray, input: InputStream): Preview {
        val dir = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "ophelia-preview-").toFile()
        val refs = HashSet<String>()
        var files = 0
        var bytes = 0L
        try {
            SQLiteDatabase.openOrCreateDatabase(File(dir, "data.db"), null).use { stage ->
                db.onCreate(stage)
                stage.beginTransaction()
                try {
                    BackupStream.read(input, password) { data ->
                        readTables(data, stage, context.filesDir, refs)
                        val buffer = ByteArray(65536)
                        while (true) {
                            val path = data.readUTF()
                            if (path.isEmpty()) break
                            validatePath(path)
                            val file = File(dir, path)
                            require(file.canonicalPath.startsWith(dir.canonicalPath + File.separator))
                            val size = data.readLong()
                            StorageBudget.requireBytes(context, dir, size, 16 * StorageBudget.MIB)
                            file.parentFile!!.mkdirs()
                            require(file.createNewFile())
                            file.outputStream().use { copyExactly(data, it, size, buffer) }
                            refs.remove(path)
                            files++
                            bytes += size
                        }
                    }
                    checkIdle(stage)
                    stage.setTransactionSuccessful()
                } finally { stage.endTransaction() }
                fun count(table: String) = DatabaseUtils.queryNumEntries(stage, table)
                return Preview(dir, count("chat"), count("message"), count("doc"), count("lorebook"),
                    files, bytes, refs.size)
            }
        } catch (t: Throwable) {
            dir.deleteRecursively()
            throw t
        }
    }

    // 交换目录与数据库共享一个提交标记。进程在中途结束时，下次打开数据库先回滚目录。
    fun recover(base: File, sql: SQLiteDatabase) = synchronized(lock) {
        val old = File(base, OLD)
        if (!old.exists()) return@synchronized
        val token = File(old, "id").takeIf { it.isFile }?.readText()
        val committed = token != null && sql.rawQuery("SELECT 1 FROM setting WHERE k=? AND v=?",
            arrayOf(MARKER, token)).use { it.moveToFirst() }
        if (!committed) {
            for (name in roots) {
                val saved = File(old, name)
                if (!saved.exists()) continue
                val dest = File(base, name)
                check(!dest.exists() || dest.deleteRecursively())
                check(saved.renameTo(dest))
            }
        }
        val trash = File(base, ".restore-done-" + UUID.randomUUID())
        check(old.renameTo(trash))
        trash.deleteRecursively()
        Unit
    }

    fun restore(context: Context, db: Db, preview: Preview, allowMissing: Boolean = false) = synchronized(lock) {
        val base = context.filesDir
        val old = File(base, OLD)
        val sql = db.writableDatabase
        recover(base, sql)
        val token = UUID.randomUUID().toString()
        val file = File(preview.dir, "data.db")
        check(file.isFile && (preview.missing == 0 || allowMissing)) { "备份缺少文件，已取消恢复" }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { stage ->
            sql.beginTransaction()
            try {
                checkIdle(sql)
                sql.delete("chat_summary", null, null)
                sql.delete("turn_memory", null, null)
                sql.delete("debug_log", null, null)
                for (name in tables.asReversed()) sql.delete(name, null, null)
                for (name in tables) rows(stage,name) { insert(sql,name,it) }
                sql.delete("file_cleanup",null,null)
                db.setSetting(MARKER, token)
                db.setSetting("credentials_encrypted_v1", "1")
                db.setSetting(AppNetwork.KEY, "1")
                check(old.mkdir())
                File(old, "id").writeText(token)
                for (name in roots) {
                    val current = File(base, name)
                    val saved = File(old, name)
                    check(if (current.exists()) current.renameTo(saved) else saved.mkdir())
                    val fresh = File(preview.dir, name)
                    check(if (fresh.exists()) fresh.renameTo(current) else current.mkdir())
                }
                sql.setTransactionSuccessful()
            } finally {
                try { sql.endTransaction() } finally { recover(base, sql) }
            }
        }
        AppNetwork.refresh(db)
        Hybrid.prepare(db)
        LoreSticky.clearAll()
        preview.close()
    }
}
