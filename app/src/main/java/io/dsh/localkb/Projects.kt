package io.dsh.localkb

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract as Contract
import org.json.JSONObject

data class Incoming(val uri:Uri,val name:String,val digest:String,val same:Long,val older:Long)
data class Batch(val items:List<Incoming>,val skipped:Int,val errors:List<String>)

object Projects {
    fun preview(context:Context,db:Db,kb:Long,files:List<Uri>,folder:Uri?,recursive:Boolean):Batch {
        val already=Library.editions(db,kb)
        val docs=db.listDocs(kb)
        val seen=mutableSetOf<String>()
        val visited=mutableSetOf<String>()
        val resolver=context.contentResolver
        val items=mutableListOf<Incoming>()
        var skipped=0
        val errors=mutableListOf<String>()
        fun add(uri:Uri,name:String) {
            if(!Extract.isSupported(name)) { skipped++;return }
            runCatching {
                val digest=requireNotNull(resolver.openInputStream(uri)).use { ImportQueue.digest(it) }
                if(!seen.add(digest)) { skipped++;return }
                val same=already.values.firstOrNull { it.fingerprint==digest }?.id ?: 0
                val old=docs.firstOrNull { it.name==name && already[it.id]?.archived==false && it.status=="ready" }?.id ?: 0
                items.add(Incoming(uri,name,digest,same,old))
            }.onFailure { errors.add("$name 无法读取") }
        }
        fun walk(tree:Uri,id:String) {
            if(!visited.add(id)) return
            val children=Contract.buildChildDocumentsUriUsingTree(tree,id)
            runCatching {
                requireNotNull(resolver.query(children,arrayOf(Contract.Document.COLUMN_DOCUMENT_ID,
                    Contract.Document.COLUMN_DISPLAY_NAME,Contract.Document.COLUMN_MIME_TYPE),null,null,null)).use {
                    while(it.moveToNext()) {
                        val key=it.getString(0)
                        if(it.getString(2)==Contract.Document.MIME_TYPE_DIR) {
                            if(recursive) walk(tree,key) else skipped++
                        } else add(Contract.buildDocumentUriUsingTree(tree,key),it.getString(1).orEmpty())
                    }
                }
            }.onFailure { errors.add("目录读取失败，请检查访问权限") }
        }
        if(folder!=null) walk(folder,Contract.getTreeDocumentId(folder))
        else files.forEach { add(it,queryName(context,it)) }
        return Batch(items,skipped,errors)
    }

    fun sourceLabel(r:JSONObject)=listOf(r.optString("kb"),r.optString("doc"),
        r.optString("version").takeIf { it.isNotBlank() }?.let { "v$it" }.orEmpty(),
        r.optString("location").ifBlank { "第${r.optInt("page")}${r.optString("unit","页")}" })
        .filter { it.isNotBlank() }.joinToString(" · ")

    fun evidence(json:String?)=Knowledge.references(json).filter { it.optBoolean("used") || it.optBoolean("picked") }
    fun save(db:Db,row:ChatRow,m:MessageRow,refs:List<JSONObject>,picked:Set<Long> = emptySet()) {
        val question=db.questionForReply(row.id,m.id)?.content.orEmpty()
        val body="## $question\n\n"+m.content
        val chosen=refs.filter { it.optBoolean("used") || it.optLong("chunk") in picked }
            .sortedByDescending { it.optBoolean("used") }
        require(chosen.isNotEmpty()) { "请先选择要收藏的原文" }
        val owner=chosen.first().optLong("kbId")
        val entries=org.json.JSONArray()
        chosen.forEach { ref ->
            val r=JSONObject(ref.toString())
            r.remove("raw")
            if(!r.optBoolean("used")) r.put("picked",true)
            entries.put(r)
        }
        db.writableDatabase.execSQL("INSERT INTO project_note(kb_id,body,refs,created) VALUES(?,?,?,?)",
            arrayOf(owner,body,entries.toString(),System.currentTimeMillis()))
    }

    fun notes(db:Db,kb:Long) =db.readableDatabase.rawQuery(
        "SELECT id,body,refs FROM project_note WHERE kb_id=? ORDER BY created DESC",arrayOf(kb.toString())).use {
        buildList { while(it.moveToNext()) add(Triple(it.getLong(0),it.getString(1),it.getString(2))) }
    }

    // Older backups contain unsent candidates. Always filter on read as well as write.
    fun markdown(db:Db,kb:Long,allowed:Set<Long> = emptySet()):String {
        val privateOwner=db.getSetting("private_$kb")=="1"
        if(privateOwner && kb !in allowed) return ""
        return notes(db,kb).mapNotNull { (_,body,json) ->
            val refs=evidence(json)
            if(refs.isEmpty() || refs.any { it.optBoolean("needsReview") } || refs.any { it.optLong("kbId")!=kb && it.optLong("kbId") !in allowed }) return@mapNotNull null
            body+"\n\n"+refs.joinToString("\n\n") { r ->
                val n=r.optInt("n")
                val status=Knowledge.stale(db,r)
                val target="ophelia://source/${r.optLong("docId")}/${r.optInt("page")}"
                "- ["+(if(n>0) "$n · " else "手选 · ")+sourceLabel(r)+"]($target) $status\n\n> "+
                    r.optString("quote").replace("\n","\n> ")
            }
        }.joinToString("\n\n---\n\n")
    }

    fun orphanNotes(db:Db)=db.readableDatabase.rawQuery(
        "SELECT id,body FROM project_note WHERE kb_id NOT IN (SELECT id FROM kb) ORDER BY created DESC",null
    ).use { c -> buildList { while(c.moveToNext()) add(c.getLong(0) to c.getString(1)) } }

    private fun foreignNotes(db:Db,kb:Long)=db.readableDatabase.rawQuery(
        "SELECT id,refs FROM project_note WHERE kb_id<>?",arrayOf(kb.toString())
    ).use { c -> buildList {
        while(c.moveToNext()) {
            val refs=Knowledge.references(c.getString(1))
            if(refs.any { it.optLong("kbId")==kb }) add(c.getLong(0) to refs)
        }
    } }
    fun copies(db:Db,kb:Long)=foreignNotes(db,kb).size
    fun removeCopies(db:Db,kb:Long) = db.transaction { sql ->
        for((id,refs) in foreignNotes(db,kb)) {
            val kept=refs.filterNot { it.optLong("kbId")==kb }
            // Preserve authored text. Flag it for review before it can be exported again.
            val removedCitation=refs.any { it.optLong("kbId")==kb && (it.optBoolean("used") || it.optBoolean("picked")) }
            if(removedCitation) kept.forEach { it.put("needsReview",true) }
            sql.execSQL("UPDATE project_note SET refs=? WHERE id=?",arrayOf(org.json.JSONArray(kept).toString(),id))
        }
    }

    fun purge(db:Db,kb:Long,cleanCopies:Boolean=true) {
        Library.affected(db,kb).forEach { db.deleteChat(it.id) }
        db.writableDatabase.delete("project_note","kb_id=?",arrayOf(kb.toString()))
        if(cleanCopies) removeCopies(db,kb)
    }

    /** Conservative, deterministic suggestions only. Never mutate the source or decide a winner. */
    fun review(db:Db,kb:Long):String {
        val facts=linkedMapOf<String,MutableSet<String>>()
        val tags=linkedMapOf<Long,MutableSet<String>>()
        val lines=linkedSetOf<String>()
        val pattern=Regex("""([\p{IsHan}A-Za-z]{1,12})(?:年龄|为|是|[：:])?\s*(\d{1,4}(?:年|月|日|岁|天|级|米|%))""")
        val rule=Regex("""([\p{IsHan}A-Za-z]{2,12}?)(禁止|不得|允许|可以|必须|不可)([^。！；\n]{1,32})""")
        val sql=db.readableDatabase
        sql.rawQuery("""SELECT d.id,d.name,s.page,s.body,l.version FROM source_unit s JOIN doc d ON d.id=s.doc_id
            JOIN library_doc l ON d.id=l.id WHERE kb_id=? AND d.status='ready' ORDER BY d.id,s.page""",arrayOf(kb.toString())).use { c ->
            while(c.moveToNext()) {
                val id=c.getLong(0)
                val text=c.getString(3)
                val label=c.getString(1)+" v"+c.getString(4)+" #"+c.getInt(2)
                fun add(key:String,value:String,tag:String) {
                    if(facts.size>1000 || key.isBlank()) return
                    tags.getOrPut(id) { mutableSetOf() }.add(tag)
                    val f=facts.getOrPut(key) { linkedSetOf() }
                    if(f.size<10) f.add("$value · $label")
                }
                pattern.findAll(text).forEach {
                    val v=it.groupValues[2]
                    add(it.groupValues[1]+"/"+v.last(),v,when(v.last()) { '岁' -> "人物"; '年','月','日' -> "时间线";else -> "数值" })
                }
                rule.findAll(text).forEach { add(it.groupValues[1]+it.groupValues[3],it.groupValues[2],"规则") }
            }
        }
        for((key,values) in facts) {
            if(values.size<2) continue
            val type=if(values.map { it.substringBefore(" · ") }.distinct().size>1) "可能冲突" else "关联"
            lines.add("$type · $key\n"+values.joinToString("\n"))
        }
        return (lines.take(80)+tags.map { (id,t) -> "建议标签 · "+db.docById(id)?.name+" · "+t.joinToString() })
            .joinToString("\n\n").ifEmpty { "暂未找到可对照的年龄、时间、规则或数值。可手动选择版本提问。" }
    }
}
