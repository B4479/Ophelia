package io.dsh.localkb

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.moe.gsvtts.TextNormalizer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SemanticSearchTest {
    private lateinit var context: Context
    private lateinit var db: Db
    private val cipher = object : CredentialCipher {
        override fun encrypt(value: String) = if (value.isEmpty() || value.startsWith("test:")) value
            else "test:" + java.util.Base64.getEncoder().encodeToString(value.toByteArray())
        override fun decrypt(value: String) = if (value.startsWith("test:"))
            String(java.util.Base64.getDecoder().decode(value.removePrefix("test:"))) else value
    }
    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("localkb.db")
        db = Db(context, cipher)
    }
    @After fun cleanup() { db.close(); context.deleteDatabase("localkb.db") }

    @Test fun desktopDenseEvidence() {
        val base=File("build/reports/knowledge").apply { mkdirs() }
        val tok=BertTokenizer.fromAssets(context,"vocab.txt")
        val items=listOf(
            "A17" to ("甲".repeat(380)+"A-17 退货期限为 14 天。"),
            "退款期限" to "年度安全培训的报名期限为三天。",
            "不同城市的住宿标准是什么？" to "不同城市的住宿标准是什么？上海450元，杭州380元。",
            "退款期限" to "购买商品后，可在七天内申请退款。",
            "请问几时打烊" to "本店营业时间为早上八点到晚上九点。",
            "退款期限" to "退 款 期 限",
            "退款期限是多少天" to "退 款 期 限 为 14 天。",
            "本店何时关门" to "本店晚上九点打烊。",
            "北京" to "北京市",
            "天气预报" to "气象预告",
            "退货政策" to "退 货 政 策",
            "西红柿" to "番茄",
            "电脑" to "计算机",
            "土豆" to "马铃薯",
            "订金能退吗" to "预付款支持全额返还。",
            "A-17" to ("甲".repeat(380)+"A-17 退货期限为 14 天。")
        )
        val ids=JSONArray()
        items.forEach { (q,d) -> ids.put(JSONArray(tok.encode(q).toList()));ids.put(JSONArray(tok.encode(d).toList())) }
        // Refresh with a desktop CPU runtime on release builds. Normal unit tests replay
        // the exact vectors and verify both the input IDs and the packaged model digest.
        val model=context.assets.open("bge-small-zh-v1.5.onnx").use { ImportQueue.digest(it) }
        val python=System.getenv("OPHELIA_ORT_PYTHON")
        val fixture=File("src/test/resources/semantic-vectors.bin")
        val data=File(base,"semantic-vectors.bin")
        if(!python.isNullOrBlank()) {
            File(base,"ids.json").writeText(ids.toString())
            val proc=ProcessBuilder(python,"../tools/semantic_vectors.py",
                File(base,"ids.json").absolutePath,data.absolutePath).redirectErrorStream(true).start()
            val log=proc.inputStream.bufferedReader().readText()
            check(proc.waitFor()==0){log}
        }
        val bytes=if(python.isNullOrBlank()) fixture.readBytes() else data.readBytes()
        val bin=java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val expected=ImportQueue.digest((model+ids.toString()).byteInputStream())
        assertEquals(expected,String(ByteArray(64).also { bin.get(it) }))
        check(bin.remaining()==items.size*2*512*4)
        val vectors=List(items.size*2) { FloatArray(512){bin.float} }
        fun vector(i:Int)=vectors[i]
        val observations=mutableListOf<String>()
        items.forEachIndexed { i,(q,body) ->
            val k=db.createKb("example"+i)
            val d=db.addDoc(k,"doc.txt","text")
            val g=db.importGeneration(d)!!
            val query=vector(i*2)
            val vec=vector(i*2+1)
            check(query.size==512 && vec.size==512)
            check(Chunker.split(body).single()==body)
            check(db.commitImportPage(d,g,1,1,body.length,listOf(Triple(1,body,vec)),body))
            db.writableDatabase.execSQL("UPDATE library_doc SET profile=? WHERE id=?",arrayOf(Library.PROFILE,d))
            db.importStatus(d,g,"ready")
            VectorBlocks.prepare(db,d)
            val row=db.chatById(db.createChat("work","work",null,k))!!
            val s=Library.resolve(db,row)
            val f=Knowledge.search(context,db,s,q,emptyList(),"") {query}
            val cut=ContextBuilder.hits(f.usable,360,1700,5,f.query).firstOrNull()
            if(i!=1 && i!=14) {
                assertEquals(q,"",f.reason)
                assertTrue(q,cut?.text?.contains(body.takeLast(8))==true)
            }
            if(i==1 || i==14) assertTrue(q,f.usable.isEmpty())
            if(i in 11..13) assertEquals(body,f.usable.single().synonym)
            val sim=query.indices.sumOf{query[it].toDouble()*vec[it]}
            observations.add("query="+q+" doc="+body.takeLast(24)+" cosine="+sim+" signals="+f.hits.map{it.signal}+
                " denseScores="+f.hits.map{it.dense}+" usable="+f.usable.size+" reason=["+f.reason+"] retainedTail="+(cut?.text?.contains(body.takeLast(8))))
        }
        File(base,"dense.txt").writeText(observations.joinToString("\n"))
    }
    @Test fun scalingExperiment() {
        val base=File("build/reports/knowledge").apply { mkdirs() }
        val rows=mutableListOf<String>()
        val q=FloatArray(512){if(it==0) 1f else 0f}
        for(n in if(System.getenv("OPHELIA_SCALE")=="extended") listOf(1000,10000,50000) else listOf(250)){
            val k=db.createKb("scale"+n)
            val d=db.addDoc(k,"demo.txt","text")
            val g=db.importGeneration(d)!!
            db.addChunks(k,d,List(n){ Triple(it+1,"条目"+it,q) })
            db.writableDatabase.execSQL("UPDATE library_doc SET profile=? WHERE id=?",arrayOf(Library.PROFILE,d))
            db.importStatus(d,g,"ready")
            VectorBlocks.prepare(db,d)
            val s=Library.resolve(db,db.chatById(db.createChat("work","bench",null,k))!!)
            fun run(v:FloatArray) = Hybrid.searchMulti(db,listOf(k),"zzzz",v,mapOf(k to 5),16,s,false)
            val none=floatArrayOf()
            val sql=db.readableDatabase
            val cond=" FROM chunk c JOIN library_doc l ON c.doc_id=l.id WHERE c.doc_id="+d+" AND l.profile=? AND length(c.emb)="
            fun count(p:String)=sql.rawQuery("SELECT count(*)"+cond+p,arrayOf(Library.PROFILE,"2048")).use { it.moveToFirst();it.getInt(0) }
            val types=sql.rawQuery("SELECT typeof(length(emb)),typeof(?),length(emb) FROM chunk WHERE doc_id="+d+" LIMIT 1",arrayOf("2048")).use { it.moveToFirst();it.getString(0)+"/"+it.getString(1)+"/"+it.getInt(2) }
            rows.add("n="+n+" SQL noCast="+count("?")+" cast="+count("CAST(? AS INTEGER)")+" types/len="+types+" keywordHits="+run(none).size+" hybridHits="+run(q).size)
            check(run(none).isEmpty() && count("CAST(? AS INTEGER)")==n && run(q).size==5)
            File(base,"scale.txt").writeText(rows.joinToString("\n"))
            repeat(3){run(none);run(q)}
            fun measure(v:FloatArray):List<Double> = List(9){kotlin.system.measureNanoTime { run(v) }/1.0e6}.sorted()
            val a=measure(none)
            val b=measure(q)
            rows.add("n="+n+" lexical_ms="+a+" dense_and_lexical_ms="+b+" median_lex="+a[4]+" median_all="+b[4])
        }
        File(base,"scale.txt").writeText(rows.joinToString("\n"))
    }
}
