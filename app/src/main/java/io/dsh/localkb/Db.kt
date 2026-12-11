package io.dsh.localkb

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class Kb(
    val id: Long,
    val name: String,
    val createdAt: Long,
    val note: String? = null,
    val topK: Int = 5,
)

data class ChatRow(
    val id: Long,
    val mode: String,
    val title: String,
    val characterId: Long?,
    val kbId: Long?,
    val createdAt: Long,
    val updatedAt: Long,
    val originChatId: Long? = null,
    val branchFromMessageId: Long? = null,
    val kbs: String? = null,
    val assistantName: String? = null,
    val assistantNote: String? = null,
    val assistantPrompt: String? = null,
    val voiceId: String? = null,
    val assistantAvatar: String? = null,
    val bgPath: String? = null,
    val bgBlur: Int = 8,
    val bgDim: Int = 60,
    val lorebookId: Long? = null,
)

data class Lorebook(
    val id: Long,
    val name: String,
    val createdAt: Long,
    val updatedAt: Long,
)

data class LoreEntry(
    val id: Long,
    val bookId: Long,
    val title: String,
    val content: String,
    val enabled: Boolean,
    val sort: Int,
    val createdAt: Long,
    val mode: String = MODE_ALWAYS,   // always / keyword / vector
    val keys: String? = null,
    val emb: FloatArray? = null,
    val keys2: String? = null,        // 次级关键词（selective 用）
    val selective: Boolean = false,   // 主关键词 + 次级关键词都要命中
    val caseSensitive: Boolean = false,
    val scanDepth: Int = 0,           // 0=只看当前消息；N=再看最近 N 条
)

data class MessageRow(
    val id: Long,
    val chatId: Long,
    val role: String,
    val content: String,
    val createdAt: Long,
    val parentId: Long? = null,
    val model: String? = null,
    val edited: Boolean = false,
    val citations: String? = null,
    val attachments: String? = null,
)

data class DebugLogRow(
    val id: Long,
    val kind: String,
    val messageId: Long?,
    val model: String?,
    val detail: String?,
    val createdAt: Long,
)

data class CharacterRow(
    val id: Long,
    val name: String,
    val avatar: String?,
    val cardJson: String,
    val voiceId: String?,
    val createdAt: Long
)

data class DocItem(
    val id: Long,
    val kbId: Long,
    val name: String,
    val pages: Int,
    val chars: Int,
    val status: String,
    val createdAt: Long,
    val srcPath: String? = null,
    val pagesDone: Int = 0,
    val kind: String = "pdf",
)

data class StoredChunk(
    val id: Long,
    val docId: Long,
    val docName: String,
    val page: Int,
    val text: String,
    val emb: FloatArray
)

data class Hit(
    val docId: Long = 0,
    val docName: String,
    val page: Int,
    val text: String,
    val score: Float,
    val dense: Float = 0f,
)

data class TurnMemory(
    val messageId: Long,
    val text: String,
    val emb: FloatArray,
)

data class ChatSummary(
    val coveredTo: Long,
    val text: String,
)

data class CloudModel(
    val id: Long,
    val type: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val notes: String? = null,
)

data class ModelSource(
    val id: Long,
    val name: String,
    val url: String,
    val builtin: Boolean = false,
)

private fun floatsToBytes(a: FloatArray): ByteArray {
    val bb = ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    for (v in a) bb.putFloat(v)
    return bb.array()
}

private fun bytesToFloats(b: ByteArray): FloatArray {
    val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
    val out = FloatArray(b.size / 4)
    for (i in out.indices) out[i] = bb.float
    return out
}

const val MODE_ALWAYS = "always"
const val MODE_KEYWORD = "keyword"
const val MODE_VECTOR = "vector"

class Db(context: Context, private val credentials: CredentialCipher = AppSecrets) : SQLiteOpenHelper(context, "localkb.db", null, 20) {

    private val attachmentRoot = java.io.File(context.applicationContext.filesDir, "attachments").canonicalFile

    private fun <T> transaction(block: (SQLiteDatabase) -> T): T {
        val database = writableDatabase
        database.beginTransaction()
        try {
            val result = block(database)
            database.setTransactionSuccessful()
            return result
        } finally { database.endTransaction() }
    }

    /** 首次安装引导：已有任一配置（云端 API / 本地对话模型）就直接标记完成。 */
    fun ensureOnboardingState(hasModel: Boolean) {
        if (getSetting("onboarding_done") != null) return
        setSetting("onboarding_done", if (hasModel) "1" else "0")
    }

    /** 世界书三模式列的自愈式补列（防止版本号已升但列没加上）。 */
    fun ensureLoreColumns() {
        val cols = HashSet<String>()
        runCatching {
            readableDatabase.rawQuery("PRAGMA table_info(lore_entry)", null).use { c ->
                while (c.moveToNext()) cols.add(c.getString(1))
            }
        }
        runCatching {
            if ("mode" !in cols) writableDatabase.execSQL("ALTER TABLE lore_entry ADD COLUMN mode TEXT NOT NULL DEFAULT 'always'")
            if ("keys" !in cols) writableDatabase.execSQL("ALTER TABLE lore_entry ADD COLUMN keys TEXT")
            if ("emb" !in cols) writableDatabase.execSQL("ALTER TABLE lore_entry ADD COLUMN emb BLOB")
            if ("keys2" !in cols) writableDatabase.execSQL("ALTER TABLE lore_entry ADD COLUMN keys2 TEXT")
            if ("selective" !in cols) writableDatabase.execSQL("ALTER TABLE lore_entry ADD COLUMN selective INTEGER NOT NULL DEFAULT 0")
            if ("case_sensitive" !in cols) writableDatabase.execSQL("ALTER TABLE lore_entry ADD COLUMN case_sensitive INTEGER NOT NULL DEFAULT 0")
            if ("scan_depth" !in cols) writableDatabase.execSQL("ALTER TABLE lore_entry ADD COLUMN scan_depth INTEGER NOT NULL DEFAULT 0")
            android.util.Log.i("DbSchema", "lore columns ensured: $cols")
        }.onFailure { android.util.Log.e("DbSchema", "ensure lore columns failed: $it") }
    }

    /** 启动自检：关键列缺失时记日志并尽力补齐。 */
    fun verifySchema() {
        ensureLoreColumns()
        val required = mapOf(
            "chat" to listOf("kbs", "voice_id", "assistant_avatar", "bg_path", "bg_blur", "bg_dim", "lorebook_id"),
            "message" to listOf("parent_id", "model", "edited", "deleted", "citations", "attachments"),
            "kb" to listOf("note", "top_k")
        )
        val missing = ArrayList<String>()
        required.forEach { (table, cols) ->
            val existing = HashSet<String>()
            runCatching {
                readableDatabase.rawQuery("PRAGMA table_info($table)", null).use { c ->
                    while (c.moveToNext()) existing.add(c.getString(1))
                }
            }
            cols.filter { it !in existing }.forEach { missing.add("$table.$it") }
        }
        if (missing.isNotEmpty()) {
            android.util.Log.e("DbSchema", "missing columns: $missing")
            log("schema_missing", null, null, missing.joinToString(","))
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (db.isReadOnly) return
        val migrated = db.rawQuery("SELECT v FROM setting WHERE k='credentials_encrypted_v1'", null)
            .use { it.moveToFirst() && it.getString(0) == "1" }
        if (migrated) return
        db.beginTransaction()
        try {
            val keys = ArrayList<Pair<Long, String>>()
            db.rawQuery("SELECT id,api_key FROM cloud_model", null).use { c ->
                while (c.moveToNext()) keys.add(c.getLong(0) to c.getString(1))
            }
            keys.forEach { (id, value) ->
                db.update("cloud_model", ContentValues().apply { put("api_key", credentials.encrypt(value)) },
                    "id=?", arrayOf(id.toString()))
            }
            for (name in listOf("llm_key", "vision_key")) {
                val value = db.rawQuery("SELECT v FROM setting WHERE k=?", arrayOf(name))
                    .use { if (it.moveToFirst()) it.getString(0) else null }
                if (value != null) db.update("setting", ContentValues().apply { put("v", credentials.encrypt(value)) },
                    "k=?", arrayOf(name))
            }
            db.execSQL("INSERT OR REPLACE INTO setting(k,v) VALUES('credentials_encrypted_v1','1')")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE kb(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, created_at INTEGER NOT NULL, note TEXT, top_k INTEGER NOT NULL DEFAULT 5)")
        db.execSQL("CREATE TABLE doc(id INTEGER PRIMARY KEY AUTOINCREMENT, kb_id INTEGER NOT NULL, name TEXT NOT NULL, pages INTEGER NOT NULL DEFAULT 0, chars INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'pending', created_at INTEGER NOT NULL, src_path TEXT, pages_done INTEGER NOT NULL DEFAULT 0, kind TEXT NOT NULL DEFAULT 'pdf')")
        db.execSQL("CREATE TABLE chunk(id INTEGER PRIMARY KEY AUTOINCREMENT, kb_id INTEGER NOT NULL, doc_id INTEGER NOT NULL, page INTEGER NOT NULL DEFAULT 0, text TEXT NOT NULL, emb BLOB NOT NULL)")
        db.execSQL("CREATE TABLE setting(k TEXT PRIMARY KEY, v TEXT)")
        db.execSQL("CREATE TABLE cloud_model(id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT NOT NULL, name TEXT NOT NULL, base_url TEXT NOT NULL, api_key TEXT NOT NULL, model TEXT NOT NULL, notes TEXT, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE chat_summary(id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id INTEGER NOT NULL, covered_to INTEGER NOT NULL, text TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_summary_chat ON chat_summary(chat_id)")
        db.execSQL("CREATE TABLE IF NOT EXISTS turn_memory(id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id INTEGER NOT NULL, message_id INTEGER NOT NULL, text TEXT NOT NULL, emb BLOB NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memory_chat ON turn_memory(chat_id)")
        db.execSQL("CREATE TABLE IF NOT EXISTS chat_lore(chat_id INTEGER NOT NULL, book_id INTEGER NOT NULL, PRIMARY KEY(chat_id, book_id))")
        db.execSQL("CREATE TABLE model_source(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, url TEXT NOT NULL, builtin INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX idx_chunk_kb ON chunk(kb_id)")
        createLoreTables(db)
        runCatching { db.execSQL("ALTER TABLE lore_entry ADD COLUMN mode TEXT NOT NULL DEFAULT 'always'") }
        runCatching { db.execSQL("ALTER TABLE lore_entry ADD COLUMN keys TEXT") }
        runCatching { db.execSQL("ALTER TABLE lore_entry ADD COLUMN emb BLOB") }
        createCharacterTable(db)
        createChatTables(db)
        ensureCurrentSchema(db)
    }

    private fun createLoreTables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS lorebook(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS lore_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, book_id INTEGER NOT NULL, title TEXT NOT NULL, content TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 1, sort INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_lore_book ON lore_entry(book_id)")
    }

    private fun createChatTables(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS chat(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, mode TEXT NOT NULL, title TEXT NOT NULL, " +
                "character_id INTEGER, kb_id INTEGER, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, " +
                "origin_chat_id INTEGER, branch_from_message_id INTEGER, " +
                "kbs TEXT, assistant_name TEXT, assistant_note TEXT, assistant_prompt TEXT, voice_id TEXT, " +
                "assistant_avatar TEXT, bg_path TEXT, bg_blur INTEGER NOT NULL DEFAULT 8, " +
                "bg_dim INTEGER NOT NULL DEFAULT 60, lorebook_id INTEGER)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS message(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id INTEGER NOT NULL, role TEXT NOT NULL, " +
                "content TEXT NOT NULL, created_at INTEGER NOT NULL, " +
                "parent_id INTEGER, model TEXT, edited INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, citations TEXT, attachments TEXT)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_message_chat ON message(chat_id)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS debug_log(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, " +
                "message_id INTEGER, model TEXT, detail TEXT, created_at INTEGER NOT NULL)"
        )
    }

    private fun createCharacterTable(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS character(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, avatar TEXT, " +
                "card_json TEXT NOT NULL, voice_id TEXT, created_at INTEGER NOT NULL)"
        )
    }

    private fun ensureColumn(db: SQLiteDatabase, table: String, name: String, definition: String) {
        val exists = db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            var found = false
            while (c.moveToNext()) if (c.getString(1) == name) found = true
            found
        }
        if (!exists) db.execSQL("ALTER TABLE $table ADD COLUMN $name $definition")
    }

    private fun ensureCurrentSchema(db: SQLiteDatabase) {
        createCharacterTable(db)
        createChatTables(db)
        createLoreTables(db)
        db.execSQL("CREATE TABLE IF NOT EXISTS cloud_model(id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT NOT NULL, name TEXT NOT NULL, base_url TEXT NOT NULL, api_key TEXT NOT NULL, model TEXT NOT NULL, notes TEXT, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS model_source(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, url TEXT NOT NULL, builtin INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS chat_summary(id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id INTEGER NOT NULL, covered_to INTEGER NOT NULL, text TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS turn_memory(id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id INTEGER NOT NULL, message_id INTEGER NOT NULL, text TEXT NOT NULL, emb BLOB NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS chat_lore(chat_id INTEGER NOT NULL, book_id INTEGER NOT NULL, PRIMARY KEY(chat_id, book_id))")
        val columns = mapOf(
            "chat" to mapOf("origin_chat_id" to "INTEGER", "branch_from_message_id" to "INTEGER",
                "kbs" to "TEXT", "assistant_name" to "TEXT", "assistant_note" to "TEXT",
                "assistant_prompt" to "TEXT", "voice_id" to "TEXT", "assistant_avatar" to "TEXT",
                "bg_path" to "TEXT", "bg_blur" to "INTEGER NOT NULL DEFAULT 8",
                "bg_dim" to "INTEGER NOT NULL DEFAULT 60", "lorebook_id" to "INTEGER",
                "revision" to "INTEGER NOT NULL DEFAULT 0"),
            "message" to mapOf("parent_id" to "INTEGER", "model" to "TEXT",
                "edited" to "INTEGER NOT NULL DEFAULT 0", "deleted" to "INTEGER NOT NULL DEFAULT 0",
                "citations" to "TEXT", "attachments" to "TEXT"),
            "doc" to mapOf("src_path" to "TEXT", "pages_done" to "INTEGER NOT NULL DEFAULT 0",
                "kind" to "TEXT NOT NULL DEFAULT 'pdf'", "import_generation" to "INTEGER NOT NULL DEFAULT 0"),
            "kb" to mapOf("note" to "TEXT", "top_k" to "INTEGER NOT NULL DEFAULT 5"),
            "lore_entry" to mapOf("mode" to "TEXT NOT NULL DEFAULT 'always'", "keys" to "TEXT", "emb" to "BLOB",
                "keys2" to "TEXT", "selective" to "INTEGER NOT NULL DEFAULT 0",
                "case_sensitive" to "INTEGER NOT NULL DEFAULT 0", "scan_depth" to "INTEGER NOT NULL DEFAULT 0")
        )
        columns.forEach { (table, fields) -> fields.forEach { (name, definition) ->
            ensureColumn(db, table, name, definition)
        } }
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_summary_chat ON chat_summary(chat_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memory_chat ON turn_memory(chat_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_chunk_doc_page ON chunk(doc_id,page)")
        db.execSQL("INSERT OR IGNORE INTO chat_lore(chat_id,book_id) SELECT id,lorebook_id FROM chat WHERE lorebook_id IS NOT NULL")
        // 所有删除/编辑入口都使派生记忆失效，包括未来新增的入口。
        db.execSQL("CREATE TRIGGER IF NOT EXISTS message_edit_memory AFTER UPDATE OF content,attachments ON message BEGIN DELETE FROM turn_memory WHERE chat_id=OLD.chat_id; DELETE FROM chat_summary WHERE chat_id=OLD.chat_id; UPDATE chat SET revision=revision+1 WHERE id=OLD.chat_id; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS message_delete_memory AFTER DELETE ON message BEGIN DELETE FROM turn_memory WHERE chat_id=OLD.chat_id; DELETE FROM chat_summary WHERE chat_id=OLD.chat_id; UPDATE chat SET revision=revision+1 WHERE id=OLD.chat_id; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS message_chat_guard BEFORE INSERT ON message WHEN NOT EXISTS(SELECT 1 FROM chat WHERE id=NEW.chat_id) BEGIN SELECT RAISE(ABORT,'chat no longer exists'); END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS message_parent_guard BEFORE INSERT ON message WHEN NEW.parent_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM message WHERE id=NEW.parent_id AND chat_id=NEW.chat_id) BEGIN SELECT RAISE(ABORT,'invalid message parent'); END")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // SQLiteOpenHelper 在升级事务中执行；补列按依赖顺序运行，异常会回滚。
        ensureCurrentSchema(db)
        if (oldVersion < 20) {
            db.delete("turn_memory", null, null)
            db.delete("chat_summary", null, null)
            db.execSQL("DELETE FROM chat_lore WHERE chat_id NOT IN (SELECT id FROM chat) OR book_id NOT IN (SELECT id FROM lorebook)")
            db.execSQL("DELETE FROM message WHERE chat_id NOT IN (SELECT id FROM chat)")
            db.execSQL("DELETE FROM chunk WHERE doc_id NOT IN (SELECT id FROM doc)")
        }
    }

    fun setDocSource(docId: Long, path: String) {
        val cv = ContentValues().apply {
            put("src_path", path)
            put("status", "queued")
        }
        writableDatabase.update("doc", cv, "id=?", arrayOf(docId.toString()))
    }

    fun docById(id: Long): DocItem? {
        readableDatabase.rawQuery(
            "SELECT id,kb_id,name,pages,chars,status,created_at,src_path,pages_done,kind FROM doc WHERE id=?",
            arrayOf(id.toString())
        ).use { c ->
            if (c.moveToNext()) return DocItem(
                c.getLong(0), c.getLong(1), c.getString(2), c.getInt(3), c.getInt(4),
                c.getString(5), c.getLong(6), c.getString(7), c.getInt(8), c.getString(9)
            )
        }
        return null
    }

    fun setDocPages(docId: Long, pages: Int) {
        val cv = ContentValues().apply { put("pages", pages) }
        writableDatabase.update("doc", cv, "id=?", arrayOf(docId.toString()))
    }

    fun updateProgress(docId: Long, pagesDone: Int, chars: Int, status: String) {
        val cv = ContentValues().apply {
            put("pages_done", pagesDone)
            put("chars", chars)
            put("status", status)
        }
        writableDatabase.update("doc", cv, "id=?", arrayOf(docId.toString()))
    }

    fun deleteChunksFrom(docId: Long, page: Int) {
        writableDatabase.delete("chunk", "doc_id=? AND page>=?", arrayOf(docId.toString(), page.toString()))
    }

    fun pendingDocs(): List<DocItem> {
        val out = ArrayList<DocItem>()
        readableDatabase.rawQuery(
            "SELECT id,kb_id,name,pages,chars,status,created_at,src_path,pages_done,kind FROM doc " +
                "WHERE status IN ('queued','parsing','embedding','paused') AND src_path IS NOT NULL",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    DocItem(
                        c.getLong(0), c.getLong(1), c.getString(2), c.getInt(3), c.getInt(4),
                        c.getString(5), c.getLong(6), c.getString(7), c.getInt(8), c.getString(9)
                    )
                )
            }
        }
        return out
    }

    fun createChat(
        mode: String,
        title: String,
        characterId: Long?,
        kbId: Long?,
        kbs: String? = null,
        assistantName: String? = null,
        assistantNote: String? = null,
        assistantPrompt: String? = null,
        voiceId: String? = null,
        assistantAvatar: String? = null,
        lorebookId: Long? = null,
        lorebookIds: List<Long> = emptyList(),
    ): Long {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("mode", mode)
            put("title", title)
            put("character_id", characterId)
            put("kb_id", kbId)
            put("created_at", now)
            put("updated_at", now)
            put("kbs", kbs ?: kbId?.let { "[$it]" })
            put("assistant_name", assistantName)
            put("assistant_note", assistantNote)
            put("assistant_prompt", assistantPrompt)
            put("voice_id", voiceId)
            put("assistant_avatar", assistantAvatar)
            put("lorebook_id", lorebookIds.firstOrNull() ?: lorebookId)
        }
        val newId = writableDatabase.insert("chat", null, cv)
        val ids = if (lorebookIds.isNotEmpty()) lorebookIds else listOfNotNull(lorebookId)
        ids.forEach { bid ->
            runCatching {
                writableDatabase.execSQL("INSERT OR IGNORE INTO chat_lore(chat_id, book_id) VALUES($newId, $bid)")
            }
        }
        return newId
    }

    fun updateChatAssistant(id: Long, name: String?, note: String?, prompt: String?, avatar: String? = null) {
        val cv = ContentValues().apply {
            put("assistant_name", name)
            put("assistant_note", note)
            put("assistant_prompt", prompt)
            put("assistant_avatar", avatar)
        }
        writableDatabase.update("chat", cv, "id=?", arrayOf(id.toString()))
    }

    fun updateChatBg(id: Long, path: String?, blur: Int, dim: Int) {
        val cv = ContentValues().apply {
            put("bg_path", path)
            put("bg_blur", blur.coerceIn(0, 25))
            put("bg_dim", dim.coerceIn(0, 85))
        }
        writableDatabase.update("chat", cv, "id=?", arrayOf(id.toString()))
    }

    fun updateChatVoice(id: Long, voiceId: String?) {
        val cv = ContentValues().apply { put("voice_id", voiceId) }
        writableDatabase.update("chat", cv, "id=?", arrayOf(id.toString()))
    }

    fun updateChatKbs(id: Long, kbsJson: String?) {
        val cv = ContentValues().apply { put("kbs", kbsJson) }
        writableDatabase.update("chat", cv, "id=?", arrayOf(id.toString()))
    }

    // ---------- 世界书 ----------
    fun listLorebooks(): List<Lorebook> {
        val out = ArrayList<Lorebook>()
        readableDatabase.rawQuery("SELECT id,name,created_at,updated_at FROM lorebook ORDER BY id DESC", null).use { c ->
            while (c.moveToNext()) out.add(Lorebook(c.getLong(0), c.getString(1), c.getLong(2), c.getLong(3)))
        }
        return out
    }

    fun lorebookById(id: Long): Lorebook? =
        listLorebooks().firstOrNull { it.id == id }

    fun createLorebook(name: String): Long {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("name", name); put("created_at", now); put("updated_at", now)
        }
        return writableDatabase.insert("lorebook", null, cv)
    }

    fun renameLorebook(id: Long, name: String) {
        val cv = ContentValues().apply { put("name", name); put("updated_at", System.currentTimeMillis()) }
        writableDatabase.update("lorebook", cv, "id=?", arrayOf(id.toString()))
    }

    fun touchLorebook(id: Long) {
        val cv = ContentValues().apply { put("updated_at", System.currentTimeMillis()) }
        writableDatabase.update("lorebook", cv, "id=?", arrayOf(id.toString()))
    }

    fun addTurnMemory(chatId: Long, messageId: Long, text: String, emb: FloatArray, expectedRevision: Long? = chatRevision(chatId)) = transaction { _ ->
        if (expectedRevision == null || chatRevision(chatId) != expectedRevision || messageById(messageId)?.chatId != chatId) return@transaction

        val cv = ContentValues().apply {
            put("chat_id", chatId); put("message_id", messageId); put("text", text)
            put("emb", floatsToBytes(emb)); put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insertOrThrow("turn_memory", null, cv)
        Unit
    }

    fun listTurnMemories(chatId: Long, limit: Int = 500): List<TurnMemory> {
        val out = ArrayList<TurnMemory>()
        readableDatabase.rawQuery(
            "SELECT t.message_id,t.text,t.emb FROM turn_memory t JOIN message m ON m.id=t.message_id AND m.chat_id=t.chat_id WHERE t.chat_id=? AND m.deleted=0 ORDER BY t.id DESC LIMIT ?",
            arrayOf(chatId.toString(), limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(TurnMemory(c.getLong(0), c.getString(1), bytesToFloats(c.getBlob(2))))
            }
        }
        return out
    }

    /** 最近 n 条消息拼成一段文本（世界书扫描范围用）。 */
    fun recentMessagesText(chatId: Long, n: Int): String {
        if (n <= 0) return ""
        val parts = ArrayList<String>()
        readableDatabase.rawQuery(
            "SELECT content FROM message WHERE chat_id=? AND deleted=0 AND role IN ('user','assistant') ORDER BY id DESC LIMIT ?",
            arrayOf(chatId.toString(), n.toString())
        ).use { c -> while (c.moveToNext()) parts.add(c.getString(0)) }
        parts.reverse()
        return parts.joinToString("\n")
    }

    fun recentMessageIds(chatId: Long, n: Int): Set<Long> {
        val ids = HashSet<Long>()
        readableDatabase.rawQuery(
            "SELECT id FROM message WHERE chat_id=? AND deleted=0 ORDER BY id DESC LIMIT ?",
            arrayOf(chatId.toString(), n.toString())
        ).use { c -> while (c.moveToNext()) ids.add(c.getLong(0)) }
        return ids
    }

    fun deleteTurnMemories(chatId: Long) {
        writableDatabase.delete("turn_memory", "chat_id=?", arrayOf(chatId.toString()))
    }

    fun latestSummary(chatId: Long): ChatSummary? {
        readableDatabase.rawQuery(
            "SELECT covered_to,text FROM chat_summary WHERE chat_id=? ORDER BY covered_to DESC, id DESC LIMIT 1",
            arrayOf(chatId.toString())
        ).use { c ->
            if (c.moveToNext()) return ChatSummary(c.getLong(0), c.getString(1))
        }
        return null
    }

    fun deleteSummary(chatId: Long) {
        writableDatabase.delete("chat_summary", "chat_id=?", arrayOf(chatId.toString()))
    }

    fun addSummary(chatId: Long, coveredTo: Long, text: String, expectedRevision: Long? = chatRevision(chatId)) = transaction { _ ->
        if (expectedRevision == null || chatRevision(chatId) != expectedRevision || messageById(coveredTo)?.chatId != chatId) return@transaction
        val cv = ContentValues().apply {
            put("chat_id", chatId); put("covered_to", coveredTo)
            put("text", text); put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insertOrThrow("chat_summary", null, cv)
        Unit
    }

    fun messagesBetween(chatId: Long, afterId: Long, beforeIdExclusive: Long): List<MessageRow> {
        val out = ArrayList<MessageRow>()
        readableDatabase.rawQuery(
            "SELECT id,chat_id,role,content,created_at,parent_id,model,edited,citations,attachments FROM message " +
                "WHERE chat_id=? AND deleted=0 AND id>? AND id<? AND role IN ('user','assistant') ORDER BY id ASC",
            arrayOf(chatId.toString(), afterId.toString(), beforeIdExclusive.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    MessageRow(
                        c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getLong(4),
                        if (c.isNull(5)) null else c.getLong(5), c.getString(6), c.getInt(7) == 1,
                        c.getString(8), c.getString(9)
                    )
                )
            }
        }
        return out
    }

    fun countChatsUsingLorebook(id: Long): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM chat WHERE lorebook_id=?", arrayOf(id.toString())).use { c ->
            return if (c.moveToNext()) c.getInt(0) else 0
        }
    }

    /** 删除集锦：同时解除会话绑定（历史消息不动）。 */
    fun deleteLorebook(id: Long) {
        writableDatabase.beginTransaction()
        try {
            writableDatabase.delete("lore_entry", "book_id=?", arrayOf(id.toString()))
            runCatching { writableDatabase.delete("chat_lore", "book_id=?", arrayOf(id.toString())) }
            writableDatabase.delete("lorebook", "id=?", arrayOf(id.toString()))
            val cv = ContentValues().apply { putNull("lorebook_id") }
            writableDatabase.update("chat", cv, "lorebook_id=?", arrayOf(id.toString()))
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    fun listLoreEntries(bookId: Long, onlyEnabled: Boolean = false): List<LoreEntry> {
        val out = ArrayList<LoreEntry>()
        val sql = "SELECT id,book_id,title,content,enabled,sort,created_at,mode,keys,emb,keys2,selective,case_sensitive,scan_depth FROM lore_entry WHERE book_id=?" +
            (if (onlyEnabled) " AND enabled=1" else "") + " ORDER BY sort ASC, id ASC"
        readableDatabase.rawQuery(sql, arrayOf(bookId.toString())).use { c ->
            while (c.moveToNext()) {
                val embBytes = c.getBlob(9)
                out.add(
                    LoreEntry(
                        c.getLong(0), c.getLong(1), c.getString(2), c.getString(3),
                        c.getInt(4) == 1, c.getInt(5), c.getLong(6),
                        mode = c.getString(7) ?: MODE_ALWAYS,
                        keys = c.getString(8),
                        emb = embBytes?.let { bytesToFloats(it) },
                        keys2 = c.getString(10),
                        selective = c.getInt(11) == 1,
                        caseSensitive = c.getInt(12) == 1,
                        scanDepth = c.getInt(13)
                    )
                )
            }
        }
        return out
    }

    fun addLoreEntry(
        bookId: Long,
        title: String,
        content: String,
        mode: String = MODE_ALWAYS,
        keys: String? = null,
        emb: FloatArray? = null,
        keys2: String? = null,
        selective: Boolean = false,
        caseSensitive: Boolean = false,
        scanDepth: Int = 0,
        enabled: Boolean = true,
    ): Long {
        val maxSort = readableDatabase.rawQuery(
            "SELECT COALESCE(MAX(sort),0) FROM lore_entry WHERE book_id=?", arrayOf(bookId.toString())
        ).use { c -> if (c.moveToNext()) c.getInt(0) else 0 }
        val cv = ContentValues().apply {
            put("book_id", bookId); put("title", title); put("content", content)
            put("enabled", if (enabled) 1 else 0); put("sort", maxSort + 1); put("created_at", System.currentTimeMillis())
            put("mode", mode); put("keys", keys)
            put("keys2", keys2); put("selective", if (selective) 1 else 0)
            put("case_sensitive", if (caseSensitive) 1 else 0); put("scan_depth", scanDepth)
            if (emb != null) put("emb", floatsToBytes(emb))
        }
        val id = writableDatabase.insert("lore_entry", null, cv)
        touchLorebook(bookId)
        return id
    }

    fun updateLoreEntry(
        id: Long,
        title: String,
        content: String,
        enabled: Boolean,
        mode: String = MODE_ALWAYS,
        keys: String? = null,
        emb: FloatArray? = null,
        keys2: String? = null,
        selective: Boolean = false,
        caseSensitive: Boolean = false,
        scanDepth: Int = 0,
    ) {
        val cv = ContentValues().apply {
            put("title", title); put("content", content); put("enabled", if (enabled) 1 else 0)
            put("mode", mode); put("keys", keys)
            put("keys2", keys2); put("selective", if (selective) 1 else 0)
            put("case_sensitive", if (caseSensitive) 1 else 0); put("scan_depth", scanDepth)
            if (emb != null) put("emb", floatsToBytes(emb))
        }
        writableDatabase.update("lore_entry", cv, "id=?", arrayOf(id.toString()))
    }

    /** 批量改模式 / 启停（mode=null 表示不动模式）。 */
    fun bulkUpdateLoreEntries(bookId: Long, mode: String? = null, enabled: Boolean? = null) {
        val cv = ContentValues()
        mode?.let { cv.put("mode", it) }
        enabled?.let { cv.put("enabled", if (it) 1 else 0) }
        if (cv.size() == 0) return
        writableDatabase.update("lore_entry", cv, "book_id=?", arrayOf(bookId.toString()))
        touchLorebook(bookId)
    }

    fun deleteLoreEntry(id: Long) {
        writableDatabase.delete("lore_entry", "id=?", arrayOf(id.toString()))
    }

    fun chatLoreIds(chatId: Long): List<Long> {
        val ids = ArrayList<Long>()
        readableDatabase.rawQuery(
            "SELECT book_id FROM chat_lore WHERE chat_id=? ORDER BY book_id", arrayOf(chatId.toString())
        ).use { c -> while (c.moveToNext()) ids.add(c.getLong(0)) }
        if (ids.isEmpty()) {
            readableDatabase.rawQuery(
                "SELECT lorebook_id FROM chat WHERE id=? AND lorebook_id IS NOT NULL", arrayOf(chatId.toString())
            ).use { c -> if (c.moveToNext()) ids.add(c.getLong(0)) }
        }
        return ids
    }

    fun setChatLorebooks(chatId: Long, ids: List<Long>) {
        writableDatabase.beginTransaction()
        try {
            writableDatabase.delete("chat_lore", "chat_id=?", arrayOf(chatId.toString()))
            ids.forEach { bid ->
                writableDatabase.execSQL("INSERT OR IGNORE INTO chat_lore(chat_id, book_id) VALUES($chatId, $bid)")
            }
            val cv = ContentValues().apply { put("lorebook_id", ids.firstOrNull()) }
            writableDatabase.update("chat", cv, "id=?", arrayOf(chatId.toString()))
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    fun setChatLorebook(chatId: Long, lorebookId: Long?) {
        runCatching {
            writableDatabase.delete("chat_lore", "chat_id=?", arrayOf(chatId.toString()))
            if (lorebookId != null) {
                writableDatabase.execSQL("INSERT OR IGNORE INTO chat_lore(chat_id, book_id) VALUES($chatId, $lorebookId)")
            }
        }
        val cv = ContentValues().apply { put("lorebook_id", lorebookId) }
        writableDatabase.update("chat", cv, "id=?", arrayOf(chatId.toString()))
    }

    fun listChats(mode: String): List<ChatRow> {
        val out = ArrayList<ChatRow>()
        readableDatabase.rawQuery(
            "SELECT id,mode,title,character_id,kb_id,created_at,updated_at,origin_chat_id,branch_from_message_id," +
                "kbs,assistant_name,assistant_note,assistant_prompt,voice_id,assistant_avatar,bg_path,bg_blur,bg_dim,lorebook_id " +
                "FROM chat WHERE mode=? AND EXISTS(SELECT 1 FROM message m WHERE m.chat_id=chat.id) " +
                "ORDER BY updated_at DESC", arrayOf(mode)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ChatRow(
                        c.getLong(0), c.getString(1), c.getString(2),
                        if (c.isNull(3)) null else c.getLong(3),
                        if (c.isNull(4)) null else c.getLong(4),
                        c.getLong(5), c.getLong(6),
                        if (c.isNull(7)) null else c.getLong(7),
                        if (c.isNull(8)) null else c.getLong(8),
                        c.getString(9), c.getString(10), c.getString(11), c.getString(12), c.getString(13), c.getString(14),
                    c.getString(15), c.getInt(16), c.getInt(17),
                    if (c.isNull(18)) null else c.getLong(18)
                    )
                )
            }
        }
        return out
    }

    fun chatById(id: Long): ChatRow? {
        readableDatabase.rawQuery(
            "SELECT id,mode,title,character_id,kb_id,created_at,updated_at,origin_chat_id,branch_from_message_id," +
                "kbs,assistant_name,assistant_note,assistant_prompt,voice_id,assistant_avatar,bg_path,bg_blur,bg_dim,lorebook_id " +
                "FROM chat WHERE id=?", arrayOf(id.toString())
        ).use { c ->
            if (c.moveToNext()) {
                return ChatRow(
                    c.getLong(0), c.getString(1), c.getString(2),
                    if (c.isNull(3)) null else c.getLong(3),
                    if (c.isNull(4)) null else c.getLong(4),
                    c.getLong(5), c.getLong(6),
                    if (c.isNull(7)) null else c.getLong(7),
                    if (c.isNull(8)) null else c.getLong(8),
                    c.getString(9), c.getString(10), c.getString(11), c.getString(12), c.getString(13), c.getString(14),
                    c.getString(15), c.getInt(16), c.getInt(17),
                    if (c.isNull(18)) null else c.getLong(18)
                )
            }
        }
        return null
    }

    fun renameChat(id: Long, title: String) {
        val cv = ContentValues().apply { put("title", title) }
        writableDatabase.update("chat", cv, "id=?", arrayOf(id.toString()))
    }

    fun touchChat(id: Long, title: String? = null) {
        val cv = ContentValues().apply {
            put("updated_at", System.currentTimeMillis())
            if (title != null) put("title", title)
        }
        writableDatabase.update("chat", cv, "id=?", arrayOf(id.toString()))
    }

    fun deleteEmptyChats() {
        runCatching {
            writableDatabase.execSQL(
                "DELETE FROM chat WHERE NOT EXISTS(SELECT 1 FROM message m WHERE m.chat_id=chat.id)"
            )
        }
    }

    fun messageCount(chatId: Long): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM message WHERE chat_id=? AND deleted=0",
            arrayOf(chatId.toString())
        ).use { c -> if (c.moveToNext()) return c.getInt(0) }
        return 0
    }

    fun deleteChat(id: Long) {
        LoreSticky.clear(id)
        val deleted = transaction { database ->
            val rows = messages(id, Int.MAX_VALUE)
            database.delete("message", "chat_id=?", arrayOf(id.toString()))
            database.delete("chat_lore", "chat_id=?", arrayOf(id.toString()))
            database.delete("turn_memory", "chat_id=?", arrayOf(id.toString()))
            database.delete("chat_summary", "chat_id=?", arrayOf(id.toString()))
            database.delete("setting", "k=?", arrayOf("gen_chat_$id"))
            database.delete("chat", "id=?", arrayOf(id.toString()))
            rows
        }
        cleanDeletedAttachments(deleted)
    }

    fun addMessage(
        chatId: Long,
        role: String,
        content: String,
        parentId: Long? = null,
        model: String? = null,
        citations: String? = null,
        attachments: String? = null,
    ): Long {
        val cv = ContentValues().apply {
            put("chat_id", chatId)
            put("role", role)
            put("content", content)
            put("created_at", System.currentTimeMillis())
            put("parent_id", parentId)
            put("model", model)
            put("citations", citations)
            put("attachments", attachments)
        }
        val id = writableDatabase.insertOrThrow("message", null, cv)
        touchChat(chatId)
        return id
    }

    fun updateMessageContent(id: Long, content: String) {
        messageById(id)?.let { LoreSticky.clear(it.chatId) }
        val cv = ContentValues().apply {
            put("content", content)
            put("edited", 1)
        }
        writableDatabase.update("message", cv, "id=?", arrayOf(id.toString()))
    }

    private fun messageById(id: Long): MessageRow? {
        val chatId = readableDatabase.rawQuery("SELECT chat_id FROM message WHERE id=?", arrayOf(id.toString())).use {
            if (it.moveToFirst()) it.getLong(0) else null
        } ?: return null
        return messages(chatId, Int.MAX_VALUE).firstOrNull { it.id == id }
    }

    fun deleteMessage(id: Long) {
        messageById(id)?.let { LoreSticky.clear(it.chatId) }
        val deleted = transaction { database ->
            val row = messageById(id) ?: return@transaction emptyList<MessageRow>()
            val reparent = ContentValues().apply { put("parent_id", row.parentId) }
            database.update("message", reparent, "chat_id=? AND parent_id=?", arrayOf(row.chatId.toString(), id.toString()))
            database.delete("message", "id=?", arrayOf(id.toString()))
            listOf(row)
        }
        cleanDeletedAttachments(deleted)
    }

    /** 仅回收真实删除的节点附件，保留其它分支共享的文件。 */
    fun deleteMessageTree(chatId: Long, id: Long): Int {
        LoreSticky.clear(chatId)
        val deleted = transaction { database ->
            val all = messages(chatId, Int.MAX_VALUE)
            val ids = MessageGraph.descendants(all, id)
            val rows = all.filter { it.id in ids }
            rows.chunked(400).forEach { part ->
                val placeholders = part.joinToString(",") { "?" }
                database.delete("message", "chat_id=? AND id IN ($placeholders)",
                    arrayOf(chatId.toString(), *part.map { it.id.toString() }.toTypedArray()))
            }
            rows
        }
        cleanDeletedAttachments(deleted)
        return deleted.size
    }

    private fun cleanDeletedAttachments(rows: List<MessageRow>) {
        val paths = rows.flatMap { row ->
            val entries = runCatching { org.json.JSONArray(row.attachments ?: "[]") }.getOrElse { org.json.JSONArray() }
            (0 until entries.length()).mapNotNull { entries.optJSONObject(it)?.optString("path") }
        }.filter { it.isNotBlank() }.distinct()
        paths.forEach { path ->
            // 查询失败时保留文件；决不能把异常等同于零引用。
            runCatching {
                val file = java.io.File(path).canonicalFile
                if (file.parentFile == attachmentRoot && attachmentRefCount(path, null) == 0) file.delete()
            }.onFailure { android.util.Log.w("Attachments", "cleanup deferred", it) }
        }
    }

    fun historyTo(chatId: Long, messageId: Long?): List<MessageRow> =
        MessageGraph.ancestors(messages(chatId, Int.MAX_VALUE), messageId)

    fun chatRevision(chatId: Long): Long? = readableDatabase.rawQuery(
        "SELECT revision FROM chat WHERE id=?", arrayOf(chatId.toString())
    ).use { if (it.moveToFirst()) it.getLong(0) else null }

    fun log(kind: String, messageId: Long?, model: String?, detail: String? = null) {
        val cv = ContentValues().apply {
            put("kind", kind)
            put("message_id", messageId)
            put("model", model)
            put("detail", detail)
            put("created_at", System.currentTimeMillis())
        }
        runCatching { writableDatabase.insert("debug_log", null, cv) }
    }

    fun listLogs(limit: Int = 200): List<DebugLogRow> {
        val out = ArrayList<DebugLogRow>()
        readableDatabase.rawQuery(
            "SELECT id,kind,message_id,model,detail,created_at FROM debug_log ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    DebugLogRow(
                        c.getLong(0), c.getString(1),
                        if (c.isNull(2)) null else c.getLong(2),
                        c.getString(3), c.getString(4), c.getLong(5)
                    )
                )
            }
        }
        return out
    }

    fun clearLogs() {
        writableDatabase.delete("debug_log", null, null)
    }

    /** 以某条消息为终点开新分支会话：复制该会话 id<=uptoId 的消息链。 */
    fun branchChat(from: ChatRow, uptoMessageId: Long): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            val cv = ContentValues().apply {
                put("mode", from.mode)
                put("title", "↳ " + from.title)
                put("character_id", from.characterId)
                put("kb_id", from.kbId)
                put("created_at", now)
                put("updated_at", now)
                put("origin_chat_id", from.id)
                put("branch_from_message_id", uptoMessageId)
                put("kbs", from.kbs ?: from.kbId?.let { "[$it]" })
                put("assistant_name", from.assistantName)
                put("assistant_note", from.assistantNote)
                put("assistant_prompt", from.assistantPrompt)
                put("voice_id", from.voiceId)
                put("assistant_avatar", from.assistantAvatar)
                put("bg_path", from.bgPath)
                put("bg_blur", from.bgBlur)
                put("bg_dim", from.bgDim)
                put("lorebook_id", from.lorebookId)
            }
            val newChatId = db.insertOrThrow("chat", null, cv)
            setChatLorebooks(newChatId, chatLoreIds(from.id))
            getSetting("gen_chat_${from.id}")?.let { setSetting("gen_chat_$newChatId", it) }

            val rows = historyTo(from.id, uptoMessageId)
            val idMap = HashMap<Long, Long>()
            for (m in rows) {
                val mappedParent = m.parentId?.let { idMap[it] }
                val mcv = ContentValues().apply {
                    put("chat_id", newChatId)
                    put("role", m.role)
                    put("content", m.content)
                    put("created_at", m.createdAt)
                    put("parent_id", mappedParent)
                    put("model", m.model)
                    put("edited", if (m.edited) 1 else 0)
                    put("citations", m.citations)
                    put("attachments", m.attachments)
                }
                idMap[m.id] = db.insertOrThrow("message", null, mcv)
            }
            db.setTransactionSuccessful()
            return newChatId
        } finally {
            db.endTransaction()
        }
    }

    fun messages(chatId: Long, limit: Int = 200): List<MessageRow> {
        val out = ArrayList<MessageRow>()
        readableDatabase.rawQuery(
            "SELECT * FROM (" +
                "SELECT id,chat_id,role,content,created_at,parent_id,model,edited,citations,attachments FROM message " +
                "WHERE chat_id=? AND deleted=0 ORDER BY id DESC LIMIT ?" +
                ") ORDER BY id ASC",
            arrayOf(chatId.toString(), limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    MessageRow(
                        c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getLong(4),
                        if (c.isNull(5)) null else c.getLong(5), c.getString(6), c.getInt(7) == 1, c.getString(8), c.getString(9)
                    )
                )
            }
        }
        return out
    }

    fun addCharacter(card: CharacterCard, voiceId: String? = null): Long {
        val cv = ContentValues().apply {
            put("name", card.name)
            put("avatar", card.avatarPath)
            put("card_json", card.rawJson)
            put("voice_id", voiceId)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("character", null, cv)
    }

    fun listCharacters(): List<CharacterRow> {
        val out = ArrayList<CharacterRow>()
        readableDatabase.rawQuery(
            "SELECT id,name,avatar,card_json,voice_id,created_at FROM character ORDER BY id DESC", null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    CharacterRow(
                        c.getLong(0), c.getString(1), c.getString(2), c.getString(3),
                        c.getString(4), c.getLong(5)
                    )
                )
            }
        }
        return out
    }

    fun updateCharacter(id: Long, name: String, cardJson: String, voiceId: String?) {
        val cv = ContentValues().apply {
            put("name", name)
            put("card_json", cardJson)
            put("voice_id", voiceId)
        }
        writableDatabase.update("character", cv, "id=?", arrayOf(id.toString()))
    }

    fun updateCharacterFull(id: Long, name: String, cardJson: String, voiceId: String?, avatar: String?) {
        val cv = ContentValues().apply {
            put("name", name)
            put("card_json", cardJson)
            put("voice_id", voiceId)
            put("avatar", avatar)
        }
        writableDatabase.update("character", cv, "id=?", arrayOf(id.toString()))
    }

    fun updateCharacterVoice(id: Long, voiceId: String?) {
        val cv = ContentValues().apply { put("voice_id", voiceId) }
        writableDatabase.update("character", cv, "id=?", arrayOf(id.toString()))
    }

    fun deleteCharacter(id: Long) {
        writableDatabase.delete("character", "id=?", arrayOf(id.toString()))
    }

    fun createKb(name: String, note: String = ""): Long {
        val cv = ContentValues().apply {
            put("name", name)
            put("note", note)
            put("top_k", 5)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("kb", null, cv)
    }

    fun updateKbTopK(id: Long, topK: Int) {
        val cv = ContentValues().apply { put("top_k", topK.coerceIn(1, 10)) }
        writableDatabase.update("kb", cv, "id=?", arrayOf(id.toString()))
    }

    fun updateKb(id: Long, name: String, note: String) {
        val cv = ContentValues().apply {
            put("name", name)
            put("note", note)
        }
        writableDatabase.update("kb", cv, "id=?", arrayOf(id.toString()))
    }

    fun listKbs(): List<Kb> {
        val out = ArrayList<Kb>()
        readableDatabase.rawQuery("SELECT id,name,created_at,note,top_k FROM kb ORDER BY id DESC", null).use { c ->
            while (c.moveToNext()) {
                out.add(Kb(c.getLong(0), c.getString(1), c.getLong(2), c.getString(3), c.getInt(4)))
            }
        }
        return out
    }

    /** 事务化删除知识库（chunk → doc → kb）。 */
    fun deleteKb(id: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("chunk", "kb_id=?", arrayOf(id.toString()))
            db.delete("doc", "kb_id=?", arrayOf(id.toString()))
            db.delete("kb", "id=?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 某附件路径是否仍被其它未删除消息引用（分支共享文件时避免误删）。 */
    fun attachmentRefCount(path: String, excludeMessageId: Long?): Int {
        // 先用 LIKE 粗筛，再解析 JSON 精确比对（避免路径子串误判）
        var count = 0
        readableDatabase.rawQuery(
            "SELECT attachments FROM message WHERE deleted=0 AND attachments IS NOT NULL AND id<>?",
            arrayOf((excludeMessageId ?: -1).toString())
        ).use { c ->
            while (c.moveToNext()) {
                val json = c.getString(0) ?: continue
                val arr = runCatching { org.json.JSONArray(json) }.getOrNull() ?: continue
                for (i in 0 until arr.length()) {
                    if (arr.optJSONObject(i)?.optString("path") == path) { count++; break }
                }
            }
        }
        return count
    }

    fun listDocs(kbId: Long): List<DocItem> {
        val out = ArrayList<DocItem>()
        readableDatabase.rawQuery(
            "SELECT id,kb_id,name,pages,chars,status,created_at,src_path,pages_done,kind FROM doc WHERE kb_id=? ORDER BY id DESC",
            arrayOf(kbId.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(
                DocItem(
                    c.getLong(0), c.getLong(1), c.getString(2), c.getInt(3), c.getInt(4),
                    c.getString(5), c.getLong(6), c.getString(7), c.getInt(8), c.getString(9)
                )
            )
        }
        return out
    }

    fun addDoc(kbId: Long, name: String, kind: String = "pdf"): Long {
        val cv = ContentValues().apply {
            put("kb_id", kbId)
            put("name", name)
            put("pages", 0)
            put("chars", 0)
            put("status", "parsing")
            put("created_at", System.currentTimeMillis())
            put("kind", kind)
        }
        return writableDatabase.insert("doc", null, cv)
    }

    fun updateDoc(id: Long, pages: Int, chars: Int, status: String) {
        val cv = ContentValues().apply {
            put("pages", pages)
            put("chars", chars)
            put("status", status)
        }
        writableDatabase.update("doc", cv, "id=?", arrayOf(id.toString()))
    }

    fun setDocStatus(id: Long, status: String) {
        val cv = ContentValues().apply { put("status", status) }
        writableDatabase.update("doc", cv, "id=?", arrayOf(id.toString()))
    }

    fun deleteDocRow(id: Long) {
        runCatching { writableDatabase.delete("doc", "id=?", arrayOf(id.toString())) }
    }

    fun deleteDoc(id: Long) {
        writableDatabase.delete("chunk", "doc_id=?", arrayOf(id.toString()))
        writableDatabase.delete("doc", "id=?", arrayOf(id.toString()))
    }

    fun listCloudModels(type: String? = null): List<CloudModel> {
        val out = ArrayList<CloudModel>()
        val sql = if (type == null)
            "SELECT id,type,name,base_url,api_key,model,notes FROM cloud_model ORDER BY id DESC"
        else
            "SELECT id,type,name,base_url,api_key,model,notes FROM cloud_model WHERE type=? ORDER BY id DESC"
        val args = if (type == null) null else arrayOf(type)
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                out.add(CloudModel(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), credentials.decrypt(c.getString(4)), c.getString(5), c.getString(6)))
            }
        }
        return out
    }

    fun cloudModelById(id: Long): CloudModel? = listCloudModels().firstOrNull { it.id == id }

    fun addCloudModel(type: String, name: String, baseUrl: String, apiKey: String, model: String, notes: String?): Long {
        val cv = ContentValues().apply {
            put("type", type); put("name", name); put("base_url", baseUrl)
            put("api_key", credentials.encrypt(apiKey)); put("model", model); put("notes", notes)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("cloud_model", null, cv)
    }

    fun updateCloudModel(id: Long, name: String, baseUrl: String, apiKey: String, model: String, notes: String?) {
        val cv = ContentValues().apply {
            put("name", name); put("base_url", baseUrl); put("api_key", credentials.encrypt(apiKey)); put("model", model); put("notes", notes)
        }
        writableDatabase.update("cloud_model", cv, "id=?", arrayOf(id.toString()))
    }

    fun deleteCloudModel(id: Long) {
        writableDatabase.delete("cloud_model", "id=?", arrayOf(id.toString()))
    }

    fun listSources(): List<ModelSource> {
        val out = ArrayList<ModelSource>()
        readableDatabase.rawQuery("SELECT id,name,url,builtin FROM model_source ORDER BY builtin DESC, id ASC", null).use { c ->
            while (c.moveToNext()) out.add(ModelSource(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3) == 1))
        }
        return out
    }

    fun addSource(name: String, url: String, builtin: Boolean = false): Long {
        val cv = ContentValues().apply {
            put("name", name); put("url", url); put("builtin", if (builtin) 1 else 0)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("model_source", null, cv)
    }

    fun updateSource(id: Long, name: String, url: String) {
        val cv = ContentValues().apply { put("name", name); put("url", url) }
        writableDatabase.update("model_source", cv, "id=?", arrayOf(id.toString()))
    }

    fun deleteSource(id: Long) {
        writableDatabase.delete("model_source", "id=?", arrayOf(id.toString()))
    }

    fun importGeneration(docId: Long): Long? = readableDatabase.rawQuery(
        "SELECT import_generation FROM doc WHERE id=?", arrayOf(docId.toString())
    ).use { if (it.moveToFirst()) it.getLong(0) else null }

    fun resetImport(docId: Long) = transaction { database ->
        database.delete("chunk", "doc_id=?", arrayOf(docId.toString()))
        database.execSQL("UPDATE doc SET pages_done=0,chars=0,status='queued',import_generation=import_generation+1 WHERE id=?", arrayOf(docId))
    }

    fun importStatus(docId: Long, generation: Long, status: String) {
        val values = ContentValues().apply { put("status", status) }
        writableDatabase.update("doc", values, "id=? AND import_generation=?", arrayOf(docId.toString(), generation.toString()))
    }

    fun commitImportPage(docId: Long, generation: Long, page: Int, total: Int,
        chars: Int, items: List<Triple<Int, String, FloatArray>>): Boolean = transaction { database ->
        if (importGeneration(docId) != generation) return@transaction false
        val document = docById(docId) ?: return@transaction false
        database.delete("chunk", "doc_id=? AND page=?", arrayOf(docId.toString(), page.toString()))
        addChunks(document.kbId, docId, items)
        val values = ContentValues().apply {
            put("pages", total); put("pages_done", page); put("chars", chars); put("status", "embedding")
        }
        database.update("doc", values, "id=?", arrayOf(docId.toString()))
        Hybrid.invalidate(document.kbId)
        true
    }

    fun addChunks(kbId: Long, docId: Long, chunks: List<Triple<Int, String, FloatArray>>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for ((page, text, emb) in chunks) {
                val cv = ContentValues().apply {
                    put("kb_id", kbId)
                    put("doc_id", docId)
                    put("page", page)
                    put("text", text)
                    put("emb", floatsToBytes(emb))
                }
                db.insertOrThrow("chunk", null, cv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun chunksOfKb(kbId: Long): List<StoredChunk> {
        val out = ArrayList<StoredChunk>()
        readableDatabase.rawQuery(
            "SELECT c.id,c.doc_id,d.name,c.page,c.text,c.emb FROM chunk c JOIN doc d ON d.id=c.doc_id WHERE c.kb_id=?",
            arrayOf(kbId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    StoredChunk(
                        c.getLong(0), c.getLong(1), c.getString(2), c.getInt(3),
                        c.getString(4), bytesToFloats(c.getBlob(5))
                    )
                )
            }
        }
        return out
    }

    fun documentText(docId: Long, page: Int): String {
        val parts = ArrayList<String>()
        readableDatabase.rawQuery("SELECT text FROM chunk WHERE doc_id=? AND page=? ORDER BY id",
            arrayOf(docId.toString(), page.toString())).use { c -> while (c.moveToNext()) parts.add(c.getString(0)) }
        return parts.joinToString("\n\n")
    }

    fun chunkCount(kbId: Long): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM chunk WHERE kb_id=?", arrayOf(kbId.toString())).use { c ->
            if (c.moveToFirst()) return c.getInt(0)
        }
        return 0
    }

    fun getSetting(key: String): String? {
        readableDatabase.rawQuery("SELECT v FROM setting WHERE k=?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) {
                val value = c.getString(0) ?: return null
                return if (key == "llm_key" || key == "vision_key") credentials.decrypt(value) else value
            }
        }
        return null
    }

    fun setSetting(key: String, value: String) {
        val cv = ContentValues().apply {
            put("k", key)
            put("v", if (key == "llm_key" || key == "vision_key") credentials.encrypt(value) else value)
        }
        writableDatabase.insertWithOnConflict("setting", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }
}
