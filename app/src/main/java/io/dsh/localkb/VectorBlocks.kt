package io.dsh.localkb

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Derived search data. chunk.emb remains the only authoritative representation,
 * and backups never contain this cache. Only completed documents participate.
 * A write to a source row invalidates the entire document in the same transaction.
 */
internal object VectorBlocks {
    const val DIM = 512
    private const val ROWS = 192
    // Even an uncompressible batch fits in one small Android CursorWindow.
    private const val BATCH_BLOCKS = 8
    private const val BATCH_RAW = 384
    private const val HEADER = 8
    private const val FORMAT = 1
    private const val RESERVE = 128L * StorageBudget.MIB

    private const val SETTING="kb_vector_cache_"
    private const val ENABLED="NOT EXISTS(SELECT 1 FROM setting WHERE k='${SETTING}'||d.kb_id AND v='0')"
    fun key(kb:Long)="$SETTING$kb"

    data class Status(val enabled:Boolean,val ready:Int,val total:Int,val bytes:Long,val enoughSpace:Boolean)

    fun status(db:Db,kb:Long):Status {
        val counts=db.readableDatabase.rawQuery("""SELECT count(*),coalesce(sum(s.ready),0),
            coalesce(sum((SELECT sum(length(b.data)) FROM vector_block b WHERE b.doc_id=d.id)),0)
            FROM doc d JOIN library_doc l ON l.id=d.id LEFT JOIN vector_state s ON s.doc_id=d.id
            WHERE d.kb_id=? AND d.status='ready' AND l.profile=?""",arrayOf(kb.toString(),Library.PROFILE)).use { c ->
            check(c.moveToFirst())
            Triple(c.getInt(0),c.getInt(1),c.getLong(2))
        }
        return Status(db.getSetting(key(kb))!="0",counts.second,counts.first,counts.third,
            StorageBudget.canCache(db.base,RESERVE))
    }

    fun setEnabled(db:Db,kb:Long,enabled:Boolean) = db.transaction { sql ->
        val args=arrayOf(kb.toString())
        check(sql.rawQuery("SELECT 1 FROM kb WHERE id=?",args).use { it.moveToFirst() }) { "知识库已删除" }
        sql.execSQL("INSERT OR REPLACE INTO setting(k,v) VALUES(?,?)",arrayOf(key(kb),if(enabled) "1" else "0"))
        if(!enabled) {
            val where="doc_id IN (SELECT id FROM doc WHERE kb_id=?)"
            sql.delete("vector_block",where,args)
            sql.delete("vector_state",where,args)
        }
    }

    fun create(sql:SQLiteDatabase) {
        sql.execSQL("""CREATE TABLE IF NOT EXISTS vector_state(
            doc_id INTEGER PRIMARY KEY, part INTEGER NOT NULL, page INTEGER NOT NULL,
            last_id INTEGER NOT NULL, ready INTEGER NOT NULL)""")
        sql.execSQL("""CREATE TABLE IF NOT EXISTS vector_block(
            doc_id INTEGER NOT NULL, part INTEGER NOT NULL, data BLOB NOT NULL,
            PRIMARY KEY(doc_id,part)) WITHOUT ROWID""")
        fun forget(doc:String) = """
            DELETE FROM vector_block WHERE doc_id=$doc;
            DELETE FROM vector_state WHERE doc_id=$doc;
        """
        for ((name,event,reference) in listOf(
            Triple("insert","INSERT","NEW"), Triple("delete","DELETE","OLD")
        )) {
            sql.execSQL("""CREATE TRIGGER IF NOT EXISTS vector_$name AFTER $event ON chunk
                WHEN EXISTS(SELECT 1 FROM vector_state WHERE doc_id=$reference.doc_id)
                BEGIN ${forget("$reference.doc_id")} END""")
        }
        sql.execSQL("""CREATE TRIGGER IF NOT EXISTS vector_change
            AFTER UPDATE OF id,kb_id,doc_id,emb,page ON chunk
            WHEN EXISTS(SELECT 1 FROM vector_state WHERE doc_id IN (OLD.doc_id,NEW.doc_id))
            BEGIN ${forget("OLD.doc_id")} ${forget("NEW.doc_id")} END""")
        sql.execSQL("""CREATE TRIGGER IF NOT EXISTS vector_doc_delete AFTER DELETE ON doc
            BEGIN ${forget("OLD.id")} END""")
    }

    private class State(val kb:Long,val part:Int,val page:Int,val last:Long)
    private class Row(val id:Long,val page:Int,val bytes:ByteArray)

    /** One short transaction per block. Concurrent imports, kills and retries are safe.
     * No work runs in onUpgrade, in a query or on the UI thread. */
    fun prepare(db:Db,doc:Long?=null,kb:Long?=null,active:()->Boolean={true}) {
        try {
            val docs = if(doc!=null) listOf(doc) else db.readableDatabase.rawQuery("""
                SELECT d.id FROM doc d JOIN library_doc l ON l.id=d.id
                LEFT JOIN vector_state s ON s.doc_id=d.id
                WHERE d.status='ready' AND l.profile=? AND coalesce(s.ready,0)=0 AND $ENABLED
                ${if(kb!=null) "AND d.kb_id=$kb" else ""}
                ORDER BY l.archived,d.id DESC""",arrayOf(Library.PROFILE)).use { c ->
                buildList { while(c.moveToNext()) add(c.getLong(0)) }
            }
            for(id in docs) {
                do {
                    if(!active() || Thread.currentThread().isInterrupted ||
                        !StorageBudget.canCache(db.base,RESERVE)) return
                    val more=db.transaction { buildPart(it,id) }
                    if(more) Thread.yield()
                } while(more)
            }
        } catch (e:SQLiteException) {
            // The user document has already committed. Cache failure must not fail the import.
            Log.w("VectorBlocks","Index deferred: "+e.javaClass.simpleName)
        }
    }

    private fun buildPart(sql:SQLiteDatabase,id:Long):Boolean {
        val state=sql.rawQuery("""SELECT d.kb_id,s.part,s.page,s.last_id FROM doc d
            JOIN library_doc l ON l.id=d.id LEFT JOIN vector_state s ON s.doc_id=d.id
            WHERE d.id=? AND d.status='ready' AND l.profile=? AND coalesce(s.ready,0)=0 AND $ENABLED""",
            arrayOf(id.toString(),Library.PROFILE)).use { c ->
            if(!c.moveToFirst()) return false
            State(c.getLong(0),c.getInt(1),c.getInt(2),c.getLong(3))
        }
        val rows=rows(sql,id,state.kb,state.page,state.last.takeIf { state.part>0 },ROWS+1)
        val more=rows.size>ROWS
        val count=minOf(rows.size,ROWS)
        val last=rows.getOrNull(count-1)
        if(last!=null) sql.execSQL("INSERT INTO vector_block(doc_id,part,data) VALUES(?,?,?)",
            arrayOf(id,state.part,pack(rows,count)))
        sql.execSQL("INSERT OR REPLACE INTO vector_state(doc_id,part,page,last_id,ready) VALUES(?,?,?,?,?)",
            arrayOf(id,state.part+if(last!=null) 1 else 0,last?.page ?: 0,last?.id ?: 0L,if(more) 0 else 1))
        return more
    }

    private fun rows(sql:SQLiteDatabase,id:Long,kb:Long,afterPage:Int,afterId:Long?,limit:Int):List<Row> {
        // idx_chunk_doc_page also stores the SQLite row id, so resume with a keyset
        // rather than rereading the first N pages on every batch.
        val seek=if(afterId==null) "" else " AND page>=? AND (page>? OR id>?)"
        val args=arrayOf(id.toString(),kb.toString())
        val after=if(afterId==null) args else args+arrayOf(afterPage.toString(),afterPage.toString(),afterId.toString())
        return sql.rawQuery("""SELECT id,page,emb FROM chunk
            WHERE doc_id=? AND kb_id=? $seek AND length(emb)=${DIM*4}
            ORDER BY page,id LIMIT $limit""",after).use { c ->
            buildList { while(c.moveToNext()) add(Row(c.getLong(0),c.getInt(1),c.getBlob(2))) }
        }
    }

    /** Identical adjacent rows share one representation, with all original IDs kept. */
    private fun pack(rows:List<Row>,count:Int):ByteArray {
        val out=ByteBuffer.allocate(HEADER+count*(DIM+20)).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(0).putInt(FORMAT)
        val v=FloatArray(DIM)
        var i=0
        while(i<count) {
            val first=i++
            while(i<count && rows[first].bytes.contentEquals(rows[i].bytes)) i++
            out.putInt(i-first)
            for(j in first until i) out.putLong(rows[j].id)
            ByteBuffer.wrap(rows[first].bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(v)
            var peak=0f
            for(x in v) peak=maxOf(peak,abs(x))
            // Unexpected but loadable values bypass pruning and use the exact path.
            if(!peak.isFinite() || peak>2f || peak<1e-15f) {
                out.putFloat(0f).putFloat(Float.POSITIVE_INFINITY)
                out.position(out.position()+DIM)
                continue
            }
            val step=peak/127f
            out.putFloat(step)
            val at=out.position()
            out.putFloat(0f)
            var residual=0.0
            var norm=0.0
            for(x in v) {
                val b=(x/step).roundToInt().coerceIn(-127,127)
                out.put(b.toByte())
                val delta=x.toDouble()-b*step.toDouble()
                residual+=delta*delta
                norm+=x.toDouble()*x
            }
            // Cauchy-Schwarz bounds the true dot error by ||q|| * ||x - step*b||.
            // The extra margin covers FP32 roundoff in both 512-element sums.
            val error=sqrt(residual)
            out.putFloat(at,(error+0.00025*(sqrt(norm)+error)).toFloat())
        }
        val data=out.array().copyOf(out.position())
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putInt(checksum(data))
        return data
    }

    private fun checksum(bytes:ByteArray) = CRC32().apply {
        update(bytes,4,bytes.size-4)
    }.value.toInt()

    internal class Probe(val query:FloatArray,val index:Int) {
        val norm=sqrt(query.sumOf { it.toDouble()*it }).toFloat()
        fun upper(data:ByteArray,start:Int,step:Float,error:Float):Float {
            if(step==0f) return Float.POSITIVE_INFINITY
            var a=0f; var b=0f; var c=0f; var d=0f
            var i=0
            while(i<DIM) {
                val p=start+i
                a+=query[i]*data[p]
                b+=query[i+1]*data[p+1]
                c+=query[i+2]*data[p+2]
                d+=query[i+3]*data[p+3]
                i+=4
            }
            return (a+b+c+d)*step+error*norm
        }
    }

    private class Document(val id:Long,val kb:Long,val count:Int)
    private class InvalidBlock(val doc:Long):Exception()
    private class Pending(val doc:Long,val kb:Long,val ids:LongArray)

    /**
     * Missing or in-progress documents always use their original embeddings.
     * A cache failure discards partial ranks before retrying with bounded reads.
     */
    fun scan(sql:SQLiteDatabase,docFilter:String,excluded:Set<Long>,compare:Boolean,
             probes:List<Probe>,cutoff:(Int,Long)->Float,offer:(Int,Long,Long,Float)->Unit,reset:()->Unit) {
        val safe=probes.all { it.norm.isFinite() && it.norm in 1e-10f..4f }
        val complete=safe && try {
            scanIndex(sql,docFilter,excluded,compare,probes,cutoff,offer,true)
        } catch (e:InvalidBlock) {
            // Discard only the derived entries for this document. Its next background
            // pass can repair them. This query will retry from the original floats.
            try {
                sql.beginTransaction()
                try {
                    val args=arrayOf(e.doc.toString())
                    sql.delete("vector_block","doc_id=?",args)
                    sql.delete("vector_state","doc_id=?",args)
                    sql.setTransactionSuccessful()
                } finally { sql.endTransaction() }
            } catch (error:SQLiteException) {
                Log.w("VectorBlocks","Repair deferred: "+error.javaClass.simpleName)
            }
            false
        } catch (e:SQLiteException) {
            Log.w("VectorBlocks","Using original vectors: "+e.javaClass.simpleName)
            false
        }
        if(!complete) {
            reset()
            scanIndex(sql,docFilter,excluded,compare,probes,cutoff,offer,false)
        }
    }

    private fun scanIndex(sql:SQLiteDatabase,docFilter:String,excluded:Set<Long>,compare:Boolean,
                          probes:List<Probe>,cutoff:(Int,Long)->Float,offer:(Int,Long,Long,Float)->Unit,
                          useCache:Boolean):Boolean {
        val pending=LinkedHashMap<Long,Pending>()
        val docs=ArrayList<Document>()
        val vector=FloatArray(DIM)
        fun score(bytes:ByteArray,key:Long,ids:LongArray) {
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(vector)
            for(probe in probes) {
                val v=probe.query
                var dot=0f
                for(i in v.indices) dot+=v[i]*vector[i]
                if(dot.isFinite() && dot>0.30f) for(id in ids) offer(probe.index,key,id,dot)
            }
        }
        fun flush():Boolean {
            if(pending.isEmpty()) return true
            sql.rawQuery("SELECT id,doc_id,kb_id,emb FROM chunk WHERE id IN (${pending.keys.joinToString()})",null).use { c ->
                while(c.moveToNext()) {
                    val entry=pending.remove(c.getLong(0)) ?: return false
                    if(entry.doc!=c.getLong(1) || entry.kb!=c.getLong(2)) return false
                    val bytes=c.getBlob(3)
                    if(bytes.size!=DIM*4) return false
                    score(bytes,if(compare) entry.doc else entry.kb,entry.ids)
                }
            }
            return pending.isEmpty()
        }
        // Android's SQLiteCursor may reexecute a large BLOB query from the
        // beginning on each window refill. Fetch only the small manifest first.
        val parts=if(useCache) "s.part" else "NULL"
        val join=if(useCache) "LEFT JOIN vector_state s ON s.doc_id=d.id AND s.ready=1" else ""
        sql.rawQuery("""SELECT d.id,d.kb_id,$parts FROM doc d
            JOIN library_doc l ON d.id=l.id $join
            WHERE $docFilter AND l.profile=? ORDER BY d.id""",arrayOf(Library.PROFILE)).use { c ->
            while(c.moveToNext()) {
                val count=if(c.isNull(2)) -1 else c.getInt(2)
                if(count!=0) docs.add(Document(c.getLong(0),c.getLong(1),count))
            }
        }

        fun consume(doc:Long,kb:Long,bytes:ByteArray):Boolean {
            val key=if(compare) doc else kb
            if(bytes.size<HEADER || bytes.size>HEADER+ROWS*(DIM+20)) throw InvalidBlock(doc)
            val data=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if(data.int!=checksum(bytes) || data.int!=FORMAT) throw InvalidBlock(doc)
            while(data.hasRemaining()) {
                if(data.remaining()<4) throw InvalidBlock(doc)
                val count=data.int
                if(count !in 1..ROWS || data.remaining()<count*8+8+DIM) throw InvalidBlock(doc)
                val idsAt=data.position()
                data.position(idsAt+8*count)
                val step=data.float
                val error=data.float
                val at=data.position()
                data.position(at+DIM)
                if(probes.none { it.upper(bytes,at,step,error)>=cutoff(it.index,key) }) continue
                val ids=LongArray(count)
                var n=0
                for(j in 0 until count) {
                    val id=data.getLong(idsAt+8*j)
                    if(id !in excluded) ids[n++]=id
                }
                if(n==0) continue
                pending[ids[0]]=Pending(doc,kb,if(n==count) ids else ids.copyOf(n))
                if(pending.size>=256 && !flush()) return false
            }
            return pending.size<32 || flush()
        }

        // Group small documents into the same read. Large documents resume by
        // (doc_id,part), the primary key, with no OFFSET scan or corpus-sized buffer.
        var next=0
        while(next<docs.size) {
            val d=docs[next++]
            when {
                d.count<0 -> {
                    var page=0
                    var last:Long?=null
                    val key=if(compare) d.id else d.kb
                    do {
                        val batch=rows(sql,d.id,d.kb,page,last,BATCH_RAW)
                        for(row in batch) if(row.id !in excluded)
                            score(row.bytes,key,longArrayOf(row.id))
                        if(batch.size<BATCH_RAW) break
                        page=batch.last().page
                        last=batch.last().id
                    } while(true)
                }
                d.count>BATCH_BLOCKS -> {
                    var start=0
                    while(start<d.count) {
                        val end=start+minOf(d.count-start,BATCH_BLOCKS)
                        sql.rawQuery("""SELECT part,data FROM vector_block WHERE doc_id=? AND part>=?
                            AND part<? ORDER BY part""",arrayOf(d.id.toString(),start.toString(),end.toString())).use { c ->
                            while(c.moveToNext()) {
                                if(c.getInt(0)!=start++) throw InvalidBlock(d.id)
                                if(!consume(d.id,d.kb,c.getBlob(1))) return false
                            }
                        }
                        if(start!=end) throw InvalidBlock(d.id)
                    }
                }
                else -> {
                    val first=next-1
                    var count=d.count
                    while(next<docs.size && docs[next].count in 1..(BATCH_BLOCKS-count))
                        count+=docs[next++].count
                    val batch=docs.subList(first,next)
                    val ids=batch.joinToString { it.id.toString() }
                    sql.rawQuery("""SELECT doc_id,part,data FROM vector_block WHERE doc_id IN ($ids)
                        ORDER BY doc_id,part""",null).use { c ->
                        for(doc in batch) for(part in 0 until doc.count) {
                            if(!c.moveToNext() || c.getLong(0)!=doc.id || c.getInt(1)!=part)
                                throw InvalidBlock(doc.id)
                            if(!consume(doc.id,doc.kb,c.getBlob(2))) return false
                        }
                        if(c.moveToNext()) throw InvalidBlock(c.getLong(0))
                    }
                }
            }
        }
        return flush()
    }
}
