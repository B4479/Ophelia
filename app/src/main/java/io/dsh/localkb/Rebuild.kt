package io.dsh.localkb

import android.database.sqlite.SQLiteDatabase

/** Build in hidden rows sharing the immutable original. Readers switch only at commit. */
object Rebuild {
    private fun lookup(sql:SQLiteDatabase, query:String, id:Long):Long? =
        sql.rawQuery(query,arrayOf(id.toString())).use { if(it.moveToFirst()) it.getLong(0) else null }

    fun stage(sql:SQLiteDatabase, original:Long) =
        lookup(sql,"SELECT stage FROM index_rebuild WHERE original=?",original)

    fun begin(db:Db,doc:DocItem,ocr:Int):Long = db.transaction { sql ->
        check(db.docById(doc.id)?.let { it.status=="ready" && it.srcPath==doc.srcPath }==true) { "原件状态已变化" }
        check(stage(sql,doc.id)==null) { "此文档正在重建" }
        val id=db.addDoc(doc.kbId,doc.name,doc.kind)
        sql.execSQL("INSERT INTO index_rebuild(original,stage) VALUES(?,?)",arrayOf(doc.id,id))
        sql.execSQL("UPDATE library_doc SET ocr_page=?,replaces=?,archived=1 WHERE id=?",arrayOf(ocr,doc.id,id))
        db.setDocSource(id,requireNotNull(doc.srcPath))
        id
    }

    fun discardFor(sql:SQLiteDatabase,original:Long) {
        val id=stage(sql,original) ?: return
        dropStage(sql,id)
    }

    private fun dropStage(sql:SQLiteDatabase,id:Long) {
        sql.delete("chunk","doc_id=?",arrayOf(id.toString()))
        // Never enqueue deletion of a file owned by the live document.
        sql.execSQL("UPDATE doc SET src_path=NULL WHERE id=?",arrayOf(id))
        sql.delete("doc","id=?",arrayOf(id.toString()))
    }

    fun finish(sql:SQLiteDatabase,id:Long,status:String,reason:String):Boolean {
        if(status !in setOf("ready","empty","failed")) return false
        val old=lookup(sql,"SELECT original FROM index_rebuild WHERE stage=?",id) ?: return false
        val from= arrayOf(id.toString())
        val target=arrayOf(old.toString())
        if(status=="ready") {
            val stats=sql.rawQuery("""SELECT d.pages,d.pages_done,d.chars,l.profile FROM doc d
                JOIN library_doc l ON d.id=l.id WHERE d.id=?""",from).use {
                check(it.moveToFirst())
                listOf(it.getInt(0),it.getInt(1),it.getInt(2),it.getString(3))
            }
            check(stats[0]==stats[1] && lookup(sql,"SELECT count(*) FROM source_unit WHERE doc_id=?",id)==(stats[0] as Int).toLong())
            check(lookup(sql,"SELECT 1 FROM chunk WHERE doc_id=? LIMIT 1",id)!=null)
            val previous=lookup(sql,"SELECT chars FROM doc WHERE id=? AND status='ready'",old) ?: error("原文已移除")
            sql.delete("chunk","doc_id=?",target)
            sql.delete("source_unit","doc_id=?",target)
            for(table in listOf("chunk","source_unit"))
                sql.execSQL("UPDATE $table SET doc_id=? WHERE doc_id=?",arrayOf(old,id))
            sql.execSQL("""UPDATE doc SET pages=?,pages_done=?,chars=?,import_generation=import_generation+1
                WHERE id=?""",arrayOf(stats[0],stats[1],stats[2],old))
            val change=if(previous!=(stats[2] as Int).toLong()) "重建前 $previous 字，现 ${stats[2]} 字" else ""
            sql.execSQL("UPDATE library_doc SET profile=?,problem=? WHERE id=?",
                arrayOf(stats[3],listOf(change,reason).filter(String::isNotBlank).joinToString(" · "),old))
        } else {
            sql.execSQL("UPDATE library_doc SET problem=? WHERE id=?",
                arrayOf("重建未完成，保留原索引 · "+reason.take(120),old))
        }
        dropStage(sql,id)
        return true
    }
}
