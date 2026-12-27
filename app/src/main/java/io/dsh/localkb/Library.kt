package io.dsh.localkb

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import java.io.File
import java.util.UUID

data class Edition(val id: Long, val version: String, val date: String, val tags: String, val archived: Boolean,
                   val problem: String, val replaces: Long, val fingerprint: String, val profile:String="", val rebuilding:Boolean=false)

data class Sources(val libraries: List<Long>, val docs: List<Long>, val key: String, val local: Boolean,
                   val mode: String, val compare: Boolean, val excluded: Set<Long>, val pins: Set<Long>)

object Library {
    const val PROFILE = "bge-small-zh-v1.5.onnx|vocab-wordpiece-v1|L2|512|split2"

    fun create(sql: SQLiteDatabase) {
        sql.execSQL("""CREATE TABLE IF NOT EXISTS library_doc(id INTEGER PRIMARY KEY, digest TEXT DEFAULT '',
            version TEXT DEFAULT '1',tags TEXT DEFAULT '',active_date TEXT DEFAULT '',archived INTEGER DEFAULT 0,
            problem TEXT DEFAULT '',profile TEXT DEFAULT '',replaces INTEGER DEFAULT 0,ocr_page INTEGER DEFAULT 0)""")
        sql.execSQL("CREATE TABLE IF NOT EXISTS index_rebuild(original INTEGER PRIMARY KEY,stage INTEGER UNIQUE NOT NULL)")
        sql.execSQL("CREATE TRIGGER IF NOT EXISTS clear_stage AFTER DELETE ON doc BEGIN DELETE FROM index_rebuild WHERE stage=OLD.id; END")
        sql.execSQL("CREATE INDEX IF NOT EXISTS lib_digest ON library_doc(digest)")
        sql.execSQL("CREATE TABLE IF NOT EXISTS source_unit(doc_id INTEGER,page INTEGER,body TEXT,method TEXT,PRIMARY KEY(doc_id,page))")
        sql.execSQL("CREATE TABLE IF NOT EXISTS project_note(id INTEGER PRIMARY KEY AUTOINCREMENT,kb_id INTEGER,body TEXT,refs TEXT,created INTEGER)")
        sql.execSQL("CREATE TABLE IF NOT EXISTS file_cleanup(path TEXT PRIMARY KEY)")
        sql.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS terms USING fts4(tokens,tokenize=simple)")
        sql.execSQL("CREATE TABLE IF NOT EXISTS indexed_chunk(id INTEGER PRIMARY KEY, length INTEGER, doc_id INTEGER)")
        sql.execSQL("""CREATE TRIGGER IF NOT EXISTS forget_chunk AFTER DELETE ON chunk BEGIN
            DELETE FROM terms WHERE docid=OLD.id;
            DELETE FROM indexed_chunk WHERE id=OLD.id;
            END""")
        sql.execSQL("""CREATE TRIGGER IF NOT EXISTS add_edition AFTER INSERT ON doc BEGIN
            INSERT OR IGNORE INTO library_doc(id) VALUES(NEW.id);
            END""")
        sql.execSQL("INSERT OR IGNORE INTO library_doc(id) SELECT id FROM doc")
        sql.execSQL("""CREATE TRIGGER IF NOT EXISTS forget_doc AFTER DELETE ON doc BEGIN
            DELETE FROM source_unit WHERE doc_id=OLD.id;
            DELETE FROM library_doc WHERE id=OLD.id;
            INSERT OR IGNORE INTO file_cleanup SELECT OLD.src_path WHERE OLD.src_path IS NOT NULL;
            END""")
    }

    fun upgradeLegacy(sql: SQLiteDatabase) {
        sql.execSQL("UPDATE chat SET kb_id=NULL,kbs=COALESCE(kbs,'[]')")
        sql.execSQL("UPDATE library_doc SET profile='legacy'")
    }

    fun ids(raw: String?): List<Long> = runCatching {
        val a = JSONArray(raw ?: "[]")
        List(a.length()) { a.getLong(it) }.filter { it > 0 }.distinct()
    }.getOrDefault(emptyList())

    private const val EDITIONS="""SELECT l.id,version,active_date,tags,archived,problem,replaces,digest,profile,r.stage
        FROM library_doc l JOIN doc d ON d.id=l.id LEFT JOIN index_rebuild r ON r.original=l.id """
    private fun edition(c:android.database.Cursor)=Edition(c.getLong(0),c.getString(1),c.getString(2),
        c.getString(3),c.getInt(4)==1,c.getString(5),c.getLong(6),c.getString(7),c.getString(8),!c.isNull(9))
    fun edition(db:Db,id:Long)=db.readableDatabase.rawQuery(EDITIONS+" WHERE l.id=?",arrayOf(id.toString()))
        .use { if(it.moveToFirst()) edition(it) else null }
    fun editions(db: Db, kb: Long) = db.readableDatabase.rawQuery(
        EDITIONS+" WHERE kb_id=? AND l.id NOT IN (SELECT stage FROM index_rebuild) ORDER BY l.id DESC",arrayOf(kb.toString())
    ).use { c -> buildMap { while(c.moveToNext()) put(c.getLong(0),edition(c)) } }

    fun activate(sql: SQLiteDatabase, id: Long) {
        sql.execSQL("""UPDATE library_doc SET archived=1 WHERE id=(SELECT replaces FROM library_doc WHERE id=?)
            AND id IN (SELECT id FROM doc WHERE kb_id=(SELECT kb_id FROM doc WHERE id=?))""", arrayOf(id,id))
    }

    fun change(db: Db, chat: Long, field: String, value: String) = db.transaction {
        db.setSetting("${field}_$chat",value)
        db.setSetting("scope_epoch_$chat",UUID.randomUUID().toString())
        it.execSQL("UPDATE chat SET revision=revision+1 WHERE id=?", arrayOf(chat))
    }

    fun resolve(db: Db, chat: ChatRow) = db.transaction { sql ->
        val id = chat.id
        val libs = ids(db.chatById(id)?.kbs)
        fun option(name: String) = db.getSetting("${name}_$id")
        val filter = option("documents")?.takeUnless { it == "*" }?.let { ids(it).toSet() }
        val local = option("local_task")=="1" || libs.any { db.getSetting("private_$it")=="1" }
        val mode = option("mode") ?: "严格资料"
        val docs = mutableListOf<Long>()
        val stamp = StringBuilder("${option("scope_epoch")}|$libs|$local|$mode")
        if (libs.isNotEmpty()) sql.rawQuery("""SELECT d.id,d.import_generation,l.version,l.active_date,l.digest,l.archived
            FROM doc d JOIN library_doc l ON d.id=l.id WHERE d.status='ready'
            AND kb_id IN (${libs.joinToString()}) ORDER BY d.id""",null).use { c ->
            while (c.moveToNext()) {
                val doc = c.getLong(0)
                if (filter?.contains(doc) ?: (c.getInt(5)==0)) {
                    docs.add(doc)
                    stamp.append("|").append((0..4).joinToString("/") { c.getString(it) })
                }
            }
        }
        val key = if (chat.mode=="work") UUID.nameUUIDFromBytes(stamp.toString().toByteArray()).toString() else ""
        Sources(libs,docs,key,local,mode,option("compare")=="1",ids(option("exclude")).toSet(),ids(option("pins")).toSet())
    }

    fun record(db:Db,source:Sources) {
        val name="source_scope_"+source.key
        if(db.getSetting(name)!=null) return
        val info=org.json.JSONObject().put("libraries",JSONArray(source.libraries)).put("mode",source.mode)
            .put("local",source.local)
        val versions=JSONArray()
        val selected=source.docs.toHashSet()
        for(kb in source.libraries) {
            editions(db,kb).values.filter { it.id in selected }.forEach { entry ->
                versions.put(JSONArray().put(entry.id).put(entry.version).put(entry.date).put(entry.fingerprint))
            }
        }
        db.setSetting(name,info.put("documents",versions).toString())
    }

    fun unit(db: Db, doc: Long, page: Int): Pair<String,String> {
        val args = arrayOf(doc.toString(),page.toString())
        val sql = db.readableDatabase
        sql.rawQuery("SELECT body,method FROM source_unit WHERE doc_id=? AND page=?",args).use {
            if (it.moveToFirst()) return it.getString(0) to it.getString(1)
        }
        val body = StringBuilder()
        sql.rawQuery("SELECT text FROM chunk WHERE doc_id=? AND page=? ORDER BY id",args).use {
            while(it.moveToNext()) {
                val t = it.getString(0)
                val n = (minOf(120,t.length,body.length) downTo 5).firstOrNull { i -> body.endsWith(t.take(i)) } ?: 0
                if(n==0 && body.isNotEmpty()) body.append('\n')
                body.append(t.drop(n))
            }
        }
        return body.toString() to "旧版检索摘录 · 可从原件重建"
    }

    fun affected(db:Db,kb:Long):List<ChatRow> {
        val historical=mutableSetOf<Long>()
        db.readableDatabase.rawQuery("""SELECT DISTINCT m.chat_id,s.v FROM message m
            JOIN setting s ON s.k='source_scope_'||m.scope_key WHERE m.scope_key<>''""",null).use {
            while(it.moveToNext()) {
                val json=runCatching { org.json.JSONObject(it.getString(1)) }.getOrNull()
                if(kb in ids(json?.optString("libraries"))) historical.add(it.getLong(0))
            }
        }
        return db.listChats("work").filter { it.id in historical || kb in ids(it.kbs) }
    }
    fun finishDeletion(db: Db,kb: Long) {
        affected(db,kb).forEach { change(db,it.id,"pins","[]") }
        drain(db)
    }

    fun drain(db: Db) {
        val root = File(db.base,"docs").canonicalFile
        val sql = db.writableDatabase
        val paths = sql.rawQuery("SELECT path FROM file_cleanup",null).use {
            buildList { while(it.moveToNext()) add(it.getString(0)) }
        }
        for (path in paths) {
            val file = File(path).canonicalFile
            if (file.parentFile==root && !DataBackup.busy &&
                !sql.rawQuery("SELECT 1 FROM doc WHERE src_path=?",arrayOf(path)).use { it.moveToFirst() } &&
                (!file.exists() || file.delete())) sql.delete("file_cleanup","path=?",arrayOf(path))
        }
    }

    fun cleanMedia(db: Db) {
        if (DataBackup.busy) return
        val keep = db.readableDatabase.rawQuery("""SELECT bg_path FROM chat UNION SELECT assistant_avatar FROM chat
            UNION SELECT avatar FROM character UNION SELECT v FROM setting""",null).use {
            buildSet { while(it.moveToNext()) if(!it.isNull(0)) add(it.getString(0)) }
        }
        for (dir in listOf("backgrounds","avatars")) File(db.base,dir).listFiles()?.filter {
            it.isFile && (it.name.startsWith("assistant_") || it.name.startsWith("chat_bg_")) &&
                it.absolutePath !in keep && it.lastModified()<System.currentTimeMillis()-3600000
        }?.forEach { it.delete() }
    }
}
