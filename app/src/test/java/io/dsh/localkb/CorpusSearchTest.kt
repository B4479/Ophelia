package io.dsh.localkb

import android.content.Context
import java.io.File
import java.util.PriorityQueue
import java.util.Random
import kotlin.math.sqrt
import kotlin.system.measureNanoTime
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A reproducible comparison against an independent full scan. No user files or network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CorpusSearchTest {
    private lateinit var context: Context
    private lateinit var db: Db
    @Before fun open() {
        context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("localkb.db")
        db=Db(context,object:CredentialCipher {
            override fun encrypt(value:String) = value
            override fun decrypt(value:String) = value
        })
    }
    @After fun close() { db.close(); context.deleteDatabase("localkb.db") }

    private fun unit(v:FloatArray):FloatArray {
        val length=sqrt(v.sumOf { it.toDouble()*it }).toFloat()
        return v.apply { for(i in indices) this[i]/=length }
    }

    /** Each vector has a common component and a random residual. A few near neighbours
     * are deliberately separated by less than one 8-bit quantization step. */
    @Test fun variedCorpus() {
        val size=System.getenv("OPHELIA_CORPUS")?.toIntOrNull()?.coerceIn(1024,1000000) ?: 1536
        val kb=db.createKb("Synthetic")
        val random=Random(1988)
        fun sample()=unit(FloatArray(512){random.nextFloat()*2-1})
        val center=sample()
        val queries=List(4){unit(sample().apply { for(i in indices) this[i]+=0.8f*center[i] })}
        val order=compareBy<Pair<Int,Float>>({ it.second }, { -it.first })
        val gold=queries.map { PriorityQueue(order) }
        val base=File("build/reports/knowledge").apply { mkdirs() }
        val report=File(base,"corpus.txt")
        report.writeText("size=$size seed=1988 dim=512\n")
        val importTime=measureNanoTime {
            for(first in 0 until size step 512) {
                val doc=db.addDoc(kb,"book$first.txt","text")
                val rows=(first until minOf(size,first+512)).map { n ->
                    val v=sample()
                    val kind=n%73
                    if(kind<queries.size) {
                        for(i in v.indices) v[i]=queries[kind][i]+(0.08f+(n%11)*0.001f)*v[i]
                    } else for(i in v.indices) v[i]+=0.8f*center[i]
                    unit(v)
                    for((j,q) in queries.withIndex()) {
                        var score=0f
                        for(i in q.indices) score+=v[i]*q[i]
                        val heap=gold[j]
                        heap.offer(n to score)
                        if(heap.size>10) heap.remove()
                    }
                    Triple(n+1,"手册条目 $n"+if(n%997==0) " 青松" else "",v)
                }
                db.addChunks(kb,doc,rows)
                db.writableDatabase.execSQL("UPDATE library_doc SET profile=? WHERE id=?",arrayOf(Library.PROFILE,doc))
                db.importStatus(doc,db.importGeneration(doc)!!,"ready")
            }
        }
        val s=Library.resolve(db,db.chatById(db.createChat("work","bench",null,kb))!!)
        val tops=mapOf(kb to 10)
        fun search(q:String,v:FloatArray)=Hybrid.searchMulti(db,listOf(kb),q,v,tops,10,s)
        val expected=gold.map { it.sortedWith(order.reversed()) }
        fun checkRanking(j:Int) {
            val found=search("海盐",queries[j])
            assertEquals("query $j",expected[j].map { it.first+1 },found.map { it.page })
            found.forEachIndexed { i,h -> assertEquals(expected[j][i].second,h.dense,0f) }
        }
        report.appendText("documents=${s.docs.size} import_ms=${importTime/1e6}\n")
        val preparing=measureNanoTime { VectorBlocks.prepare(db) }
        val blocks=db.readableDatabase.rawQuery("SELECT count(*),sum(length(data)) FROM vector_block",null).use {
            check(it.moveToFirst() && it.getInt(0)>0)
            it.getInt(0) to it.getLong(1)
        }
        report.appendText("index_ms=${preparing/1e6} blocks=${blocks.first} bytes=${blocks.second}\n")
        val ready=db.readableDatabase.rawQuery("SELECT count(*) FROM vector_state WHERE ready=1",null)
            .use { it.moveToFirst(); it.getInt(0) }
        assertEquals(s.docs.size,ready)
        val cold=measureNanoTime { checkRanking(0) }
        report.appendText("cold_ms=${cold/1e6}\n")
        queries.indices.forEach { checkRanking(it) }
        report.appendText("gold_10x4=PASS\n")
        val blank=floatArrayOf()
        fun record(label:String, query:(Int)->Unit) {
            val times=List(if(size>=10000) 9 else 3) { j ->
                measureNanoTime { query(j%queries.size) }/1e6
            }.sorted()
            report.appendText("$label median_ms=${times[times.size/2]} samples=$times\n")
        }
        record("vector") { checkRanking(it) }
        record("common") { assertEquals(10,search("手册",blank).size) }
        record("phrase") {
            val found=search("手册条目",blank)
            assertEquals(10,found.size)
            assertTrue(found.all { it.signal==4 && "手册条目" in it.text })
        }
        record("rare") {
            val found=search("青松",blank)
            assertEquals(minOf(10,(size+996)/997),found.size)
            assertTrue(found.all { "青松" in it.text })
        }
        record("titles") {
            val found=search("book",blank)
            assertEquals(minOf(10,s.docs.size),found.size)
            assertEquals(s.docs.take(10),found.map { it.docId })
        }
        record("hybrid") { assertTrue(search("青松",queries[it]).first().text.contains("青松")) }
        Synonyms.save(db,kb,Synonyms.Vocabulary(true,"指南=手册\n词条=手册条目"))
        record("alias") {
            val found=search("指南",blank)
            assertEquals(10,found.size)
            assertTrue(found.all { it.synonym=="手册" && it.signal==3 })
        }
        record("longAlias") {
            val found=search("词条",blank)
            assertEquals(10,found.size)
            assertTrue(found.all { it.synonym=="手册条目" && it.signal==3 })
        }
    }
}
