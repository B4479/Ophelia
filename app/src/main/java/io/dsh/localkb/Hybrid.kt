package io.dsh.localkb

import android.database.sqlite.SQLiteDatabase
import java.text.Normalizer
import java.util.PriorityQueue

/** Built once per chunk. Index terms are ASCII so vendor FTS tokenizers agree on Han and identifiers. */
object Hybrid {
    private val lex = Regex("""[\p{IsHan}]+|[a-z0-9]+(?:[._/-][a-z0-9]+)*""")
    private val filler = setOf("什么","多少","可以","如何","怎么","是否","哪些","目前","资料","根据","比较","对比","这个","那个","请问","情况","规定","需要","分别","变化")
    private val generic = setOf("期限","标准","时间","要求","价格","金额","条件","日期","政策","次数","规则","说明","安排","流程","范围")
    private val separator=Regex("(?<=[a-z0-9])[._/-](?=[a-z0-9])")
    // Match in source coordinates even when the query omits punctuation in a part number.
    fun focus(text:String,query:String):IntRange? {
        val terms=tokenize(query).distinct().take(48)
        val normalized=norm(text)
        val candidates=terms.mapNotNull { term ->
            val compact=term.filter { it.isLetterOrDigit() }
            if(compact.isEmpty()) return@mapNotNull null
            val range=if(compact.any(Char::isDigit) && compact.length in 2..96) {
                val pattern=compact.map { Regex.escape(it.toString()) }.joinToString("[._/ -]?")
                Regex(pattern,RegexOption.IGNORE_CASE).find(text)?.range
                    ?: if(normalized.length==text.length) Regex(pattern).find(normalized)?.range else null
            } else {
                val i=text.indexOf(term,ignoreCase=true)
                if(i<0) null else i until i+term.length
            }
            range?.let { it to (compact.length + if(compact.any(Char::isDigit)) 100 else if(term in generic) -10 else 0) }
        }
        return candidates.maxByOrNull { it.second }?.first
    }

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
    fun index(sql: SQLiteDatabase, id: Long, docId: Long, text: String) {
        val words = tokenize(text,true)
        sql.execSQL("INSERT OR REPLACE INTO terms(docid,tokens) VALUES(?,?)",arrayOf(id,words.joinToString(" ",transform=::encoded)))
        sql.execSQL("INSERT OR REPLACE INTO indexed_chunk(id,length,doc_id) VALUES(?,?,?)",arrayOf(id,text.length,docId))
    }
    fun prepare(db: Db) {
        // The covering index fits vastly more rows per page than chunk (text +
        // 2 KiB of vector data). Don't load that table on every application start.
        val incomplete=db.readableDatabase.rawQuery("""SELECT 1 FROM chunk c INDEXED BY idx_chunk_doc_page
            LEFT JOIN indexed_chunk i ON i.id=c.id WHERE i.id IS NULL LIMIT 1""",null).use { it.moveToFirst() }
        var last=0L
        while(incomplete && db.transaction { sql ->
            val batch = sql.rawQuery("""SELECT c.id,c.doc_id,c.text FROM chunk c LEFT JOIN indexed_chunk i ON i.id=c.id
                WHERE i.id IS NULL AND c.id>? ORDER BY c.id LIMIT 64""",arrayOf(last.toString())).use {
                buildList { while(it.moveToNext()) add(Triple(it.getLong(0),it.getLong(1),it.getString(2))) }
            }
            batch.forEach { (id,doc,text) -> index(sql,id,doc,text);last=id }
            batch.size==64
        }) { Thread.yield() }
        // v23 indexes did not store document IDs. Backfill only metadata, in short
        // transactions. A lookup before this completes still resolves the source row.
        last=0L
        val needsDocIds=db.readableDatabase.rawQuery("SELECT 1 FROM indexed_chunk WHERE doc_id IS NULL LIMIT 1",null)
            .use { it.moveToFirst() }
        while(needsDocIds && db.transaction { sql ->
            val end=sql.rawQuery("""SELECT max(id) FROM (SELECT id FROM indexed_chunk
                WHERE doc_id IS NULL AND id>? ORDER BY id LIMIT 512)""",arrayOf(last.toString())).use {
                if(!it.moveToFirst() || it.isNull(0)) return@transaction false
                it.getLong(0)
            }
            sql.execSQL("""UPDATE indexed_chunk SET doc_id=(SELECT doc_id FROM chunk WHERE id=indexed_chunk.id)
                WHERE id>? AND id<=? AND doc_id IS NULL""",arrayOf(last,end))
            last=end
            true
        }) { Thread.yield() }
    }

    fun search(db: Db,kbId: Long,query: String,queryVec: FloatArray,topK: Int=5) =
        searchMulti(db,listOf(kbId),query,queryVec,mapOf(kbId to topK),topK)

    private data class Candidate(val id:Long, val score:Float, val synonym:String?)
    private data class Rank(val position:Int, val score:Float, val synonym:String?)

    private class Ranking(val limit:Int) {
        private val queue = PriorityQueue<Candidate>(compareBy({it.score},{-it.id}))
        val full:Boolean get()=queue.size==limit
        val cutoff:Float get() = if (queue.size<limit) 0.30f else queue.element().score
        fun offer(id:Long, score:Float, synonym:String?=null) {
            if(queue.size>=limit) {
                val worst=queue.element()
                if(score<worst.score || score==worst.score && id>worst.id) return
            }
            queue.add(Candidate(id,score,synonym))
            if(queue.size>limit) queue.remove()
        }
        fun ranks() = queue.sortedWith(compareByDescending<Candidate> { it.score }.thenBy { it.id })
            .mapIndexed { index,item -> item.id to Rank(index,item.score,item.synonym) }
    }

    private class Fused(val id:Long,val lexical:Rank?,val dense:Rank?,val signal:Int,val score:Float)
    private val worstFirst=compareBy<Fused>({it.score},{-it.id})

    /** In comparison mode each document gets its best passage before any gets
     * a second. With enough documents, merge ranks first and only fetch the
     * global winners. Ties are deterministic and match the final display order. */
    private fun fuse(lexical:Map<Long,Ranking>,dense:Map<Long,Ranking>,pins:Map<Long,Long>,
                     titles:Map<Long,Long>,compare:Boolean,limit:Int):Map<Long,Fused> {
        val extras=(titles+pins).entries.groupBy({it.value},{it.key})
        val groups=lexical.keys+dense.keys+extras.keys
        val onePerDocument=compare && groups.size>=limit
        val winners=PriorityQueue(worstFirst)
        val selected=LinkedHashMap<Long,Fused>()
        for(key in groups) {
            val text=lexical[key]?.ranks()?.toMap().orEmpty()
            val vectors=dense[key]?.ranks()?.toMap().orEmpty()
            var best:Fused?=null
            val additional=extras[key].orEmpty()
            // A title contributes one unique document. For equal unranked title
            // scores, later IDs cannot win, while pins and ranked hits stay eligible.
            val included=if(compare || additional.size<=limit) additional
                else additional.filter { it in pins }+additional.asSequence()
                    .filterNot { it in pins || it in text || it in vectors }.sorted().take(limit).toList()
            for(id in text.keys+vectors.keys+included) {
                val a=text[id]
                val b=vectors[id]
                val signal=when(id) { in pins -> 5; in titles -> 4; else -> a?.score?.toInt() ?: 0 }
                val boost=when { signal>=4 -> signal.toFloat(); a?.synonym!=null -> 3f; else -> 0f }
                val score=boost+(a?.let { 1f/(12+it.position) } ?: 0f)+(b?.let { 1f/(12+it.position) } ?: 0f)
                val item=Fused(id,a,b,signal,score)
                if(!onePerDocument) selected[id]=item
                else if(best==null || worstFirst.compare(item,best)>0) best=item
            }
            if(best!=null) {
                winners.add(best)
                if(winners.size>limit) winners.remove()
            }
        }
        for(item in winners) selected[item.id]=item
        return selected
    }

    private fun lengthBonus(length:Int) = 0.2f/(1+length/350f)

    // The v23+ index stores all surviving bigrams of a Han run consecutively.
    // Keep repeated pairs and their order. A partial match on the first pair
    // alone can otherwise cause thousands of unnecessary source reads.
    private fun literalMatch(word:String):String {
        val terms=tokenize(word)
        if(terms.size==1) return encoded(terms.first())
        return terms.joinToString(" ",prefix="\"",postfix="\"",transform=::encoded)
    }

    /**
     * For a single library, an exact term (or any one of its aliases) can
     * contribute at most 32 rows. A shorter row always outranks a longer row
     * within that posting list. Keep only IDs and lengths in the sort, then
     * verify long words and English word boundaries in small batches.
     */
    private fun exactPostings(sql:SQLiteDatabase,where:String,words:List<String>,rank:Ranking,
                              probeOnly:Boolean=false) {
        val seen=HashSet<Long>()
        for((index,word) in words.withIndex()) {
            val hanPair=word.length==2 && word.all { it.code>127 }
            val match=literalMatch(word)
            var found=0
            val select="""SELECT i.id,i.length FROM terms
                CROSS JOIN indexed_chunk i ON i.id=terms.docid
                CROSS JOIN doc d ON d.id=coalesce(i.doc_id,(SELECT doc_id FROM chunk WHERE id=i.id))
                CROSS JOIN library_doc l ON l.id=d.id
                WHERE terms MATCH ? AND $where ORDER BY i.length,i.id"""
            fun collect(limit:String) = sql.rawQuery(select+limit,arrayOf(match)).use { c ->
                val batch=LinkedHashMap<Long,Int>()
                while(found<32) {
                    batch.clear()
                    while(batch.size<64 && c.moveToNext()) batch[c.getLong(0)]=c.getInt(1)
                    if(batch.isEmpty()) break
                    if(!hanPair) {
                        val ids=batch.keys.joinToString()
                        sql.rawQuery("SELECT id,text FROM chunk WHERE id IN ($ids)",null).use { original ->
                            while(original.moveToNext()) {
                                if(Synonyms.find(norm(original.getString(1)),word)<0) batch.remove(original.getLong(0))
                            }
                        }
                    }
                    for((id,length) in batch) {
                        if(seen.add(id)) {
                            val bonus=lengthBonus(length)
                            if(index==0) rank.offer(id,4.7f+bonus)
                            else rank.offer(id,3.90f+bonus*0.4f,word)
                        }
                        if(++found==32) break
                    }
                    if(c.isAfterLast) break
                }
                c.count
            }
            // Let SQLite use a bounded top-N sorter even for common long aliases.
            // If the first window contains too many false positives (e.g. CPU_1),
            // keep looking. A phrase probe already has its own full fallback.
            val count=collect(if(hanPair) " LIMIT 32" else " LIMIT 64")
            if(count==64 && found<32 && !probeOnly) collect(" LIMIT -1 OFFSET 64")
            if(index==0 && found==32) break
        }
    }

    fun location(kind: String, page: Int, body: String): String = when(kind) {
        "pdf","pptx","image" -> "第 $page 页"
        "epub" -> "第 $page 章"
        "csv","xlsx" -> body.lineSequence().first().take(48)+" · 第 $page 组"
        else -> "第 $page 节"
    }

    fun searchMulti(db: Db, kbIds: List<Long>, query: String, queryVec: FloatArray, topKs: Map<Long,Int>,
                    topK: Int, scope: Sources?=null, compare: Boolean=false): List<Hit> =
        searchBatch(db,kbIds,listOf(query to queryVec),topKs,topK,scope,compare)

    /** Score all follow-up variants during a single cursor pass per dimension. */
    fun searchBatch(db: Db,kbIds:List<Long>,queries:List<Pair<String,FloatArray>>,topKs:Map<Long,Int>,
                    topK:Int,scope:Sources?,compare:Boolean):List<Hit> {
        if(topK<=0 || queries.isEmpty() || kbIds.isEmpty() || scope?.docs?.isEmpty()==true) return emptyList()
        val sql = db.readableDatabase
        val filter = if(scope==null) "l.archived=0" else "d.id IN (${scope.docs.joinToString()})"
        val base = """ FROM chunk c JOIN doc d ON c.doc_id=d.id AND c.kb_id=d.kb_id
            JOIN library_doc l ON d.id=l.id JOIN kb k ON k.id=c.kb_id """
        val documents="d.kb_id IN (${kbIds.joinToString()}) AND d.status='ready' AND $filter"
        val excluded=scope?.excluded.orEmpty()
        fun omit(alias:String) = if(excluded.isEmpty()) "" else " AND $alias.id NOT IN (${excluded.joinToString()})"
        val where = " WHERE c.kb_id IN (${kbIds.joinToString()}) AND d.status='ready' AND $filter"+omit("c")
        val pins = scope?.pins.orEmpty()
        val group = if(compare) "d.id" else "c.kb_id"
        val pinnedGroups=buildMap<Long,Long> {
            for(batch in (pins-excluded).chunked(400)) {
                sql.rawQuery("SELECT c.id,$group"+base+where+" AND c.id IN (${batch.joinToString()})",null).use { c ->
                    while(c.moveToNext()) put(c.getLong(0),c.getLong(1))
                }
            }
        }
        val scores=List(queries.size) { mutableMapOf<Long,Ranking>() }
        for((dim,indices) in queries.indices.groupBy { queries[it].second.size }) {
            if(dim==0) continue
            if(dim==VectorBlocks.DIM) {
                val probes=indices.map { VectorBlocks.Probe(queries[it].second,it) }
                VectorBlocks.scan(sql,documents,excluded,compare,probes,
                    cutoff={index,key -> scores[index][key]?.cutoff ?: 0.30f},
                    offer={index,key,id,score -> scores[index].getOrPut(key) { Ranking(32) }.offer(id,score)},
                    reset={ indices.forEach { scores[it].clear() } })
                continue
            }
            val vector=FloatArray(dim)
            sql.rawQuery("SELECT c.id,$group,c.emb"+base+where+" AND l.profile=? AND length(c.emb)=CAST(? AS INTEGER)",
                arrayOf(Library.PROFILE,(dim*4).toString())).use { c ->
                while(c.moveToNext()) {
                    java.nio.ByteBuffer.wrap(c.getBlob(2)).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(vector)
                    val id=c.getLong(0)
                    val key=c.getLong(1)
                    for(index in indices) {
                        val v=queries[index].second
                        var score=0f
                        for(i in v.indices) score+=v[i]*vector[i]
                        if(score.isFinite() && score>0.30f)
                            scores[index].getOrPut(key) { Ranking(32) }.offer(id,score)
                    }
                }
            }
        }
        val vocabulary = if(queries.any { it.first.length<=40 }) kbIds.associateWith { Synonyms.load(db,it) }
            else emptyMap()
        return queries.indices.flatMap { index ->
            val lexRanks = mutableMapOf<Long,Ranking>()
            val vecRanks=scores[index]
            val query=queries[index].first
            val q = norm(query)
            val tokens = tokenize(query).distinct().take(48)
            val phrases = Regex("""[“"]([^”"]+)[”"]""").findAll(q).map { it.groupValues[1] }.toList()
            // Each group uses only its own vocabulary. Even if hundreds of projects
            // define the same word differently, FTS sees at most one group at a time.
            val groups=kbIds.groupBy { kb -> vocabulary[kb]?.let { Synonyms.plan(it,q) } }
            val short=q.length==2 && q.all { it.code>127 } && tokens.singleOrNull()==q
            val identifiers=tokens.any { t -> t.any(Char::isDigit) }
            for((plan,libs) in groups) {
                val restrict=if(libs.size==kbIds.size) "" else " AND d.kb_id IN (${libs.joinToString()})"
                val words=if(plan==null) listOf(q) else listOf(plan.subject)+plan.alternatives
                val bare=plan!=null && plan.qualifiers.isEmpty() && !plan.hours
                if(!compare && libs.size==1 && (bare || short && plan==null)) {
                    exactPostings(sql,documents+omit("i")+restrict,words,lexRanks.getOrPut(libs.first()) { Ranking(32) })
                    continue
                }
                if(plan==null && !compare && libs.size==1 && q.length in 3..16 &&
                    tokens.size==q.length-1 && tokens.all { it.length==2 && it.all { c -> c.code>127 } }) {
                    // If all lexical slots are taken by verified literal phrases,
                    // fetching every partial bigram cannot change the ranking.
                    val exact=Ranking(32)
                    exactPostings(sql,documents+omit("i")+restrict,listOf(q),exact,probeOnly=true)
                    if(exact.full) {
                        lexRanks[libs.first()]=exact
                        continue
                    }
                }
                if(short && plan==null) {
                    val bucket=if(compare) "d.id" else "d.kb_id"
                    sql.rawQuery("""SELECT i.id,$bucket,i.length FROM terms
                        CROSS JOIN indexed_chunk i ON i.id=terms.docid
                        CROSS JOIN doc d ON d.id=coalesce(i.doc_id,(SELECT doc_id FROM chunk WHERE id=i.id))
                        CROSS JOIN library_doc l ON l.id=d.id
                        WHERE terms MATCH ? AND $documents${omit("i")}$restrict""",arrayOf(encoded(q))).use { c ->
                        while(c.moveToNext()) {
                            val score=4.7f+lengthBonus(c.getInt(2))
                            lexRanks.getOrPut(c.getLong(1)) { Ranking(32) }.offer(c.getLong(0),score)
                        }
                    }
                    continue
                }
                val match=if(plan==null) tokens.joinToString(" OR ",transform=::encoded)
                    else words.joinToString(" OR ",transform=::literalMatch)
                if(match.isEmpty()) continue
                // Keep text out of the potentially very long FTS cursor. Fetch it
                // by primary key in small batches regardless of the number of hits.
                sql.rawQuery("""SELECT i.id FROM terms
                    CROSS JOIN indexed_chunk i ON i.id=terms.docid
                    CROSS JOIN doc d ON d.id=coalesce(i.doc_id,(SELECT doc_id FROM chunk WHERE id=i.id))
                    CROSS JOIN library_doc l ON l.id=d.id
                    WHERE terms MATCH ? AND $documents${omit("i")}$restrict""",
                    arrayOf(match)).use { postings ->
                    val ids=ArrayList<Long>(192)
                    while(true) {
                        ids.clear()
                        while(ids.size<192 && postings.moveToNext()) ids.add(postings.getLong(0))
                        if(ids.isEmpty()) break
                        val bucket=if(compare) "doc_id" else "kb_id"
                        sql.rawQuery("SELECT id,$bucket,text FROM chunk WHERE id IN (${ids.joinToString()})",null).use { c ->
                            while(c.moveToNext()) {
                                val original=c.getString(2)
                                val bonus=lengthBonus(original.length)
                                val body=norm(original)
                                if(plan!=null) {
                                    // A partial bigram, a substring of an English identifier or a
                                    // qualifier on its own is never proof of a synonym match.
                                    if(!plan.qualifies(body)) continue
                                    val direct=plan.contains(body,plan.subject)
                                    val alias=if(direct) null else plan.match(body) ?: continue
                                    val score=if(direct) 4.7f+bonus else 3.90f+bonus*0.4f
                                    lexRanks.getOrPut(c.getLong(1)) { Ranking(32) }.offer(c.getLong(0),score,alias)
                                    continue
                                }
                                val compact=if(identifiers) body.replace(separator,"") else body
                                val matches=tokens.count { it in body || it in compact }
                                val exact=q in body || q in compact || phrases.any { it in body }
                                if(!exact && matches==0) continue
                                val signal = when {
                                    exact -> 4
                                    tokens.size>1 && matches==1 && tokens.any { it in generic && it in body } -> 1
                                    matches>0 && (matches>=2 || tokens.size<=3 || tokens.any { t -> t.any(Char::isDigit) && t in body }) -> 3
                                    matches>0 -> 1
                                    else -> 0
                                }
                                val score=signal+(matches.toFloat()/tokens.size.coerceAtLeast(1))*0.7f+bonus
                                lexRanks.getOrPut(c.getLong(1)) { Ranking(32) }.offer(c.getLong(0),score)
                            }
                        }
                    }
                }
            }
            val names=if(q.isBlank()) emptyMap() else sql.rawQuery("""SELECT
                (SELECT MIN(c.id) FROM chunk c INDEXED BY idx_chunk_doc_page WHERE c.doc_id=d.id${omit("c")}),
                ${if(compare) "d.id" else "d.kb_id"},d.name
                FROM doc d JOIN library_doc l ON d.id=l.id
                WHERE $documents AND instr(lower(d.name),?)>0""",arrayOf(q)).use { c ->
                val latin=q.all { it in 'a'..'z' } && (q.length<=3 || groups.keys.any { it!=null })
                buildMap {
                    while(c.moveToNext()) if(!c.isNull(0) && (!latin || Synonyms.find(norm(c.getString(2)),q)>=0))
                        put(c.getLong(0),c.getLong(1))
                }
            }
            val selected=fuse(lexRanks,vecRanks,pinnedGroups,names,compare,topK)
            val results = mutableListOf<Hit>()
            for (batch in selected.keys.chunked(400)) {
                sql.rawQuery("""SELECT c.id,d.id,d.name,c.page,c.text,c.kb_id,c.position,d.kind,l.version,k.name,l.active_date"""+
                    base+where+" AND c.id IN (${batch.joinToString()})",null).use { c ->
                    while(c.moveToNext()) {
                        val id = c.getLong(0)
                        val item=selected.getValue(id)
                        val a=item.lexical
                        val b=item.dense
                        val signal=item.signal
                        val score=item.score
                        val page=c.getInt(3)
                        val body=c.getString(4)
                        results.add(Hit(c.getLong(1),c.getString(2),page,body,score,b?.score ?: 0f,id,c.getLong(5),
                            location(c.getString(7),page,body),c.getInt(6),a!=null,
                            c.getString(8)+c.getString(10).let { if(it.isBlank()) "" else " · $it" }, c.getString(9),signal,a?.synonym))
                    }
                }
            }
            val ordered = results.sortedWith(compareByDescending<Hit> { it.score }.thenBy { it.chunkId })
            val accepted = mutableListOf<Hit>()
            val byDocument=mutableMapOf<Long,MutableList<Hit>>()
            val perLibrary=mutableMapOf<Long,Int>()
            for(hit in ordered) {
                val used=perLibrary[hit.kbId] ?: 0
                if(!compare && used >= (topKs[hit.kbId] ?: 5)) continue
                val previous=byDocument.getOrPut(hit.docId) { mutableListOf() }
                if(previous.any { it.text==hit.text ||
                       (hit.page==it.page && kotlin.math.abs(hit.position-it.position)<minOf(it.text.length,hit.text.length)/2) }) continue
                previous.add(hit)
                perLibrary[hit.kbId]=used+1
                accepted.add(hit)
                if((if(compare) byDocument.size else accepted.size)>=topK) break
            }
            (if(compare) (accepted.distinctBy { it.docId }+accepted).distinctBy { it.chunkId } else accepted).take(topK)
        }
    }
}
