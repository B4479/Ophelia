package io.dsh.localkb

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29,34])
class VectorBlocksTest {
    private lateinit var context:Context
    private lateinit var db:Db
    private var kb=0L
    private val sql get()=db.writableDatabase
    private val cipher=object:CredentialCipher {
        override fun encrypt(value:String)=value
        override fun decrypt(value:String)=value
    }
    @Before fun open() {
        context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("localkb.db")
        db=Db(context,cipher)
        kb=db.createKb("Offline")
    }
    @After fun close() { db.close(); context.deleteDatabase("localkb.db") }

    private fun row(x:Float=1f,y:Float=0f)=FloatArray(512).apply { this[0]=x; this[1]=y }
    private fun count(query:String)=sql.rawQuery(query,null).use { it.moveToFirst(); it.getInt(0) }
    private fun blocks(doc:Long)=count("SELECT count(*) FROM vector_block WHERE doc_id=$doc")
    private fun complete(doc:Long)=count("SELECT count(*) FROM vector_state WHERE ready=1 AND doc_id=$doc")==1
    private fun ready(doc:Long) {
        sql.execSQL("UPDATE library_doc SET profile=? WHERE id=?",arrayOf(Library.PROFILE,doc))
        db.importStatus(doc,db.importGeneration(doc)!!,"ready")
    }
    private fun add(n:Int=1,lib:Long=kb,name:String="base",v:(Int)->FloatArray={row()}):Long {
        val doc=db.addDoc(lib,name,"text")
        db.addChunks(lib,doc,List(n) { Triple(it+1,"资料$doc-$it",v(it)) })
        ready(doc)
        return doc
    }
    private fun hits()=Hybrid.search(db,kb,"探针",row(),10)
    private fun source(vararg docs:Long)=Sources(listOf(kb),docs.toList(),"",true,"搜原文",false,emptySet(),emptySet())

    @Test fun partialPacksResumeAndSearchCombinesReadyAndRawRows() {
        val done=add { row(.82f) }
        val interrupted=add(1703) { i -> if(i==1702) row(.97f) else row(.48f) }
        VectorBlocks.prepare(db,done)
        var calls=0
        VectorBlocks.prepare(db,interrupted) { ++calls<=1 }
        assertTrue(complete(done))
        assertEquals(1,blocks(interrupted))
        assertFalse(complete(interrupted))
        val before=hits()
        assertEquals(interrupted,before.first().docId)
        assertEquals(1703,before.first().page)
        assertEquals(done,before[1].docId)
        VectorBlocks.prepare(db)
        assertTrue(complete(interrupted))
        assertEquals(9,blocks(interrupted))
        assertEquals(before,hits())
        VectorBlocks.prepare(db)
        assertEquals(9,blocks(interrupted))
    }

    @Test fun sourceEditsInvalidateOnlyTheAffectedDocument() {
        val a=add(5) { row(.8f) }
        val b=add { row(.9f) }
        VectorBlocks.prepare(db)
        db.addChunks(kb,a,listOf(Triple(9,"补充段落",row())))
        assertFalse(complete(a))
        assertTrue(complete(b))
        assertEquals(0,blocks(a))
        assertEquals("补充段落",hits().first().text)
        VectorBlocks.prepare(db,a)
        sql.execSQL("UPDATE chunk SET emb=zeroblob(2048) WHERE doc_id=$a")
        assertEquals(0,blocks(a))
        assertEquals(b,hits().single().docId)
        VectorBlocks.prepare(db,a)
        sql.execSQL("DELETE FROM chunk WHERE doc_id=$a AND page=1")
        assertFalse(complete(a))
        db.deleteDoc(b)
        assertEquals(0,blocks(b))
        assertFalse(complete(b))
        assertTrue(hits().isEmpty())
    }

    @Test fun brokenOrMissingDerivedDataFallsBackAndCanBeRebuilt() {
        val doc=add(401) { if(it==399) row() else row(.77f) }
        val other=add { row(.87f) }
        val expected=hits()
        for(change in listOf("UPDATE vector_block SET data=zeroblob(length(data))", "DELETE FROM vector_block")) {
            VectorBlocks.prepare(db)
            assertTrue(complete(doc))
            sql.execSQL("$change WHERE doc_id=$doc AND part=1")
            assertEquals(expected,hits())
            assertFalse(complete(doc))
            assertTrue(complete(other))
            VectorBlocks.prepare(db)
            assertEquals(3,blocks(doc))
            assertEquals(expected,hits())
        }
    }

    @Test fun unavailableCacheAndOutOfRangeQueriesStillUseOriginalRows() {
        val doc=add(770) { if(it==769) row(.9f) else row(.6f) }
        val before=hits()
        VectorBlocks.prepare(db)
        assertTrue(complete(doc))
        val outside=Hybrid.search(db,kb,"探针",row(5f),10)
        assertEquals(before.map { it.chunkId },outside.map { it.chunkId })
        assertEquals(4.5f,outside.first().dense,0f)
        sql.execSQL("DROP TABLE vector_block")
        assertEquals(before,hits())
    }

    @Test fun exactTiesFollowIdAndDoNotCrossFiltersOrQueryVariants() {
        val a=add(400)
        val b=add { row(.6f,.8f) }
        val wrong=add()
        val archived=add()
        val foreign=add(lib=db.createKb("Other"))
        val new=add { floatArrayOf(1f) }
        VectorBlocks.prepare(db)
        sql.execSQL("UPDATE library_doc SET archived=1 WHERE id=$archived")
        sql.execSQL("UPDATE library_doc SET profile='old' WHERE id=$wrong")
        val ids=hits().map { it.chunkId }
        assertEquals(ids.sorted(),ids)
        assertEquals(10,ids.distinct().size)
        val s=source(a,b,wrong,new,foreign).copy(excluded=setOf(ids.first()))
        val qs=listOf("探针" to row(),"第二种" to row(0f,1f))
        val combined=Hybrid.searchBatch(db,listOf(kb),qs,mapOf(kb to 3),3,s,false)
        assertEquals(listOf(a,a,a,b),combined.map { it.docId })
        assertEquals(ids.drop(1).take(3),combined.take(3).map { it.chunkId })
        assertEquals(.8f,combined.last().dense,0f)
        assertEquals(archived,Hybrid.searchMulti(db,listOf(kb),"",row(),mapOf(kb to 1),1,source(archived)).single().docId)
        assertTrue(Hybrid.searchMulti(db,listOf(kb),"",row(),mapOf(kb to 1),1,source(wrong,new,foreign)).isEmpty())
    }

    @Test fun comparisonWinnersRespectFilenamesPinsPerDocumentAndScope() {
        val docs=List(64) { n -> add(4,name=if(n==42) "青松手册" else "book$n") { row(.4f+it/8f) } }
        VectorBlocks.prepare(db)
        val pin=count("SELECT max(id) FROM chunk WHERE doc_id=${docs.last()}").toLong()
        val scope=source(*docs.toLongArray()).copy(pins=setOf(pin))
        fun query(s:Sources,n:Int)=Hybrid.searchMulti(db,listOf(kb),"青松",row(),mapOf(kb to 1),n,s,true)
        val result=query(scope,5)
        assertEquals(pin,result.first().chunkId)
        assertEquals(listOf(docs.last(),docs[42])+docs.take(3),result.map { it.docId })
        assertEquals(query(scope,70).take(5),result)
        assertEquals(docs[42],query(scope.copy(excluded=setOf(pin)),1).first().docId)
        assertTrue(query(scope,0).isEmpty())
    }

    @Test fun upgrade23WorksBeforeAndAfterLazyBackfillAndRebuild() {
        val doc=db.addDoc(kb,"original.txt","text")
        db.setDocSource(doc,File(context.filesDir,"original.txt").path)
        db.addChunks(kb,doc,listOf(Triple(1,"旧版手册",row())))
        ready(doc)
        for(trigger in listOf("vector_insert","vector_delete","vector_change","vector_doc_delete","indexed_chunk_move"))
            sql.execSQL("DROP TRIGGER $trigger")
        sql.execSQL("DROP TABLE vector_block")
        sql.execSQL("DROP TABLE vector_state")
        sql.execSQL("CREATE TABLE old_idx(id INTEGER PRIMARY KEY, length INTEGER)")
        sql.execSQL("INSERT INTO old_idx SELECT id,length FROM indexed_chunk")
        sql.execSQL("DROP TABLE indexed_chunk")
        sql.execSQL("ALTER TABLE old_idx RENAME TO indexed_chunk")
        sql.version=23
        db.close()
        db=Db(context,cipher)
        assertEquals(24,sql.version)
        fun lexical()=Hybrid.search(db,kb,"手册",floatArrayOf(),5).single()
        assertEquals(doc,lexical().docId)
        assertEquals(doc,hits().single().docId)
        Hybrid.prepare(db)
        VectorBlocks.prepare(db)
        assertTrue(complete(doc))
        assertEquals(doc.toInt(),count("SELECT doc_id FROM indexed_chunk"))
        val stage=Rebuild.begin(db,db.docById(doc)!!,0)
        val generation=db.importGeneration(stage)!!
        check(db.commitImportPage(stage,generation,1,1,4,listOf(Triple(1,"新版手册",row(.6f))),"新版手册"))
        assertEquals("旧版手册",lexical().text)
        ready(stage)
        assertEquals(0,blocks(doc))
        VectorBlocks.prepare(db)
        assertTrue(complete(doc))
        assertEquals("新版手册",lexical().text)
        assertEquals(doc.toInt(),count("SELECT doc_id FROM indexed_chunk"))
        assertEquals(.6f,hits().single().dense,0f)
    }

    @Test fun cacheOptOutIsDurableEvenWhenAnImportIsInFlight() {
        val a=add(300)
        val second=db.createKb("B")
        val b=add(lib=second)
        val expected=hits()
        VectorBlocks.prepare(db)
        assertEquals(1,VectorBlocks.status(db,kb).ready)
        assertTrue(VectorBlocks.status(db,kb).bytes>0)
        VectorBlocks.setEnabled(db,kb,false)
        assertEquals(0L,VectorBlocks.status(db,kb).bytes)
        assertEquals(0,blocks(a))
        assertTrue(complete(b))
        VectorBlocks.prepare(db,a)
        VectorBlocks.prepare(db)
        assertFalse(complete(a))
        assertEquals(expected,hits())
        VectorBlocks.setEnabled(db,kb,true)
        VectorBlocks.prepare(db,kb=kb)
        assertTrue(complete(a))
        assertEquals(expected,hits())
        db.deleteKb(kb)
        assertNull(db.getSetting(VectorBlocks.key(kb)))
        assertTrue(complete(b))
    }

    @Test fun backupRoundTripRebuildsDerivedRowsAndPreservesVocabulary() {
        val doc=add()
        val dict=Synonyms.Vocabulary(false,"星海项目=代号北斗")
        Synonyms.save(db,kb,dict)
        VectorBlocks.prepare(db)
        assertTrue(complete(doc))
        val stream=ByteArrayOutputStream()
        val pass="test-pass".toCharArray()
        DataBackup.export(context,db,pass,stream)
        val extra=add()
        VectorBlocks.prepare(db)
        Synonyms.save(db,kb,Synonyms.Vocabulary())
        DataBackup.preview(context,db,pass,stream.toByteArray().inputStream()).use { preview ->
            DataBackup.restore(context,db,preview,true)
        }
        assertEquals(dict,Synonyms.load(db,kb))
        assertEquals(0,blocks(extra))
        assertFalse(complete(doc))
        assertEquals(doc,hits().single().docId)
        VectorBlocks.prepare(db)
        assertTrue(complete(doc))
        assertEquals(doc,hits().single().docId)
    }
}
