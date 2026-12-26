package io.dsh.localkb

import android.database.sqlite.SQLiteDatabase
import java.text.Normalizer
import java.util.PriorityQueue

/** Built once per chunk. Index terms are ASCII so vendor FTS tokenizers agree on Han and identifiers. */
object Hybrid {
    private val lex = Regex("""[\p{IsHan}]+|[a-z0-9]+(?:[._/-][a-z0-9]+)*""")
    private val filler = setOf("什么","多少","可以","如何","怎么","是否","哪些","目前","资料","根据","比较","对比","这个","那个","请问","情况","规定","需要","分别","变化")
    fun norm(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase().trim()
    fun tokenize(s: String, building: Boolean = false) = buildList {
        for (m in lex.findAll(norm(s))) {
            val t = m.value
            if(t.first().code>127) {
                if(building || t.length==1 && s.trim().length<=2) addAll(t.map { it.toString() })
                addAll(t.windowed(2).filterNot { it in filler })
            } else {
                add(t)
                val compact = t.filter { it.isLetterOrDigit() }
                if(compact!=t) {
                    add(compact)
                    if(building) addAll(t.split(Regex("[._/-]")))
                }
            }
        }
    }.filter { it.length in 1..96 }

    private fun encoded(term: String) = "x"+term.map { it.code.toString(16).padStart(4,'0') }.joinToString("")
    fun index(sql: SQLiteDatabase, id: Long, text: String) {
        val words = tokenize(text,true)
        sql.execSQL("INSERT OR REPLACE INTO terms(docid,tokens) VALUES(?,?)",arrayOf(id,words.joinToString(" ",transform=::encoded)))
        sql.execSQL("INSERT OR REPLACE INTO indexed_chunk VALUES(?,?)",arrayOf(id,text.length))
    }
    fun prepare(db: Db) {
        var last=0L
        while(db.transaction { sql ->
            val batch = sql.rawQuery("""SELECT c.id,c.text FROM chunk c LEFT JOIN indexed_chunk i ON i.id=c.id
                WHERE i.id IS NULL AND c.id>? ORDER BY c.id LIMIT 64""",arrayOf(last.toString())).use {
                buildList { while(it.moveToNext()) add(it.getLong(0) to it.getString(1)) }
            }
            batch.forEach { (id,text) -> index(sql,id,text);last=id }
            batch.size==64
        }) { Thread.yield() }
    }

    fun search(db: Db,kbId: Long,query: String,queryVec: FloatArray,topK: Int=5) =
        searchMulti(db,listOf(kbId),query,queryVec,mapOf(kbId to topK),topK)

    private class Ranking(val limit: Int) {
        private val queue = PriorityQueue<Pair<Long,Float>>(compareBy({it.second},{-it.first}))
        fun offer(id: Long, score: Float) {
            queue.add(id to score)
            if(queue.size>limit) queue.remove()
        }
        fun ranks() = queue.sortedWith(compareByDescending<Pair<Long,Float>> { it.second }.thenBy { it.first })
            .mapIndexed { index,pair -> pair.first to (index to pair.second) }.toMap()
    }

    fun location(kind: String, page: Int, body: String): String = when(kind) {
        "pdf","pptx","image" -> "第 $page 页"
        "epub" -> "第 $page 章"
        "csv","xlsx" -> body.lineSequence().first().take(48)+" · 第 $page 组"
        else -> "第 $page 节"
    }

    fun searchMulti(db: Db, kbIds: List<Long>, query: String, queryVec: FloatArray, topKs: Map<Long,Int>,
                    topK: Int, scope: Sources?=null, compare: Boolean=false): List<Hit> {
        if(kbIds.isEmpty() || scope?.docs?.isEmpty()==true) return emptyList()
        val sql = db.readableDatabase
        val q = norm(query)
        val tokens = tokenize(query).distinct().take(48)
        val phrases = Regex("""[“"]([^”"]+)[”"]""").findAll(q).map { it.groupValues[1] }.toList()
        val filter = if(scope==null) "l.archived=0" else "d.id IN (${scope.docs.joinToString()})"
        val base = """ FROM chunk c JOIN doc d ON c.doc_id=d.id AND c.kb_id=d.kb_id
            JOIN library_doc l ON d.id=l.id JOIN kb k ON k.id=c.kb_id """
        val where = " WHERE c.kb_id IN (${kbIds.joinToString()}) AND d.status='ready' AND $filter"+
            (if(scope?.excluded.isNullOrEmpty()) "" else " AND c.id NOT IN (${scope!!.excluded.joinToString()})")
        val lexRanks = mutableMapOf<Long,Ranking>()
        val vecRanks = mutableMapOf<Long,Ranking>()
        val pins = scope?.pins.orEmpty()
        val group = if(compare) "d.id" else "c.kb_id"
        if(tokens.isNotEmpty()) {
            sql.rawQuery("SELECT c.id,$group,c.text,i.length,d.name"+base+
                " JOIN terms ON terms.docid=c.id JOIN indexed_chunk i ON i.id=c.id"+where+" AND terms MATCH ?",
                arrayOf(tokens.joinToString(" OR ",transform=::encoded))).use { c ->
                while(c.moveToNext()) {
                    val body = norm(c.getString(2))
                    val compact=if(tokens.any { t -> t.any(Char::isDigit) }) body.replace(Regex("(?<=[a-z0-9])[._/-](?=[a-z0-9])"),"") else body
                    val matches=tokens.count { it in body || it in compact }
                    val exact=q in body || q in compact || phrases.any { it in body }
                    val signal = when {
                        exact -> 4
                        matches>0 && (matches>=2 || tokens.size<=3 || tokens.any { t -> t.any(Char::isDigit) && t in body }) -> 3
                        matches>0 -> 1
                        else -> 0
                    }
                    val score = signal + (matches.toFloat()/tokens.size)*0.7f + 0.2f/(1+c.getInt(3)/350f)
                    lexRanks.getOrPut(c.getLong(1)) { Ranking(32) }.offer(c.getLong(0),score)
                }
            }
        }
        if(queryVec.isNotEmpty()) {
            sql.rawQuery("SELECT c.id,$group,c.emb"+base+where+" AND l.profile=? AND length(c.emb)=?",
                arrayOf(Library.PROFILE,(queryVec.size*4).toString())).use { c ->
                while (c.moveToNext()) {
                    val v = bytesToFloats(c.getBlob(2))
                    var score = 0f
                    for(i in v.indices) score+=v[i]*queryVec[i]
                    if(score.isFinite() && score>0.30f)
                        vecRanks.getOrPut(c.getLong(1)) { Ranking(32) }.offer(c.getLong(0),score)
                }
            }
        }
        val kw = lexRanks.values.flatMap { it.ranks().entries }.associate { it.toPair() }
        val vec = vecRanks.values.flatMap { it.ranks().entries }.associate { it.toPair() }
        val names = if(q.isBlank()) emptyList() else sql.rawQuery("SELECT MIN(c.id)"+base+where+
            " AND instr(lower(d.name),?)>0 GROUP BY d.id",arrayOf(q)).use {
            buildList { while(it.moveToNext()) add(it.getLong(0)) }
        }
        val results = mutableListOf<Hit>()
        for (batch in (pins+kw.keys+vec.keys+names).chunked(400)) {
            sql.rawQuery("""SELECT c.id,d.id,d.name,c.page,c.text,c.kb_id,c.position,d.kind,l.version,k.name,l.active_date"""+
                base+where+" AND c.id IN (${batch.joinToString()})",null).use { c ->
                while(c.moveToNext()) {
                    val id = c.getLong(0)
                    val a=kw[id]
                    val b=vec[id]
                    val signal=when(id) { in pins -> 5; in names -> 4; else -> a?.second?.toInt() ?: 0 }
                    val score=(if(signal>=4) signal.toFloat() else 0f)+(a?.let { 1f/(12+it.first) } ?: 0f)+
                        (b?.let { 1f/(12+it.first) } ?: 0f)
                    val page=c.getInt(3)
                    val body=c.getString(4)
                    results.add(Hit(c.getLong(1),c.getString(2),page,body,score,b?.second ?: 0f,id,c.getLong(5),
                        location(c.getString(7),page,body),c.getInt(6),a!=null,
                        c.getString(8)+c.getString(10).let { if(it.isBlank()) "" else " · $it" }, c.getString(9),signal))
                }
            }
        }
        val ordered = results.sortedWith(compareByDescending<Hit> { it.score }.thenBy { it.chunkId })
        val accepted = mutableListOf<Hit>()
        for(hit in ordered) {
            if(accepted.any { it.docId==hit.docId && (it.text==hit.text ||
                   (hit.page==it.page && kotlin.math.abs(hit.position-it.position)<minOf(it.text.length,hit.text.length)/2)) }) continue
            if(!compare && accepted.count { it.kbId==hit.kbId } >= (topKs[hit.kbId] ?: 5)) continue
            accepted.add(hit)
        }
        return (if(compare) (accepted.distinctBy { it.docId }+accepted).distinctBy { it.chunkId } else accepted).take(topK)
    }
}
