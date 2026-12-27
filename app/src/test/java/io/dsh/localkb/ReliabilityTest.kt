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
@Config(sdk = [29, 34])
class ReliabilityTest {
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
        AppNetwork.refresh(db)
    }
    @After fun cleanup() { db.close(); context.deleteDatabase("localkb.db") }

    private fun document(kb:Long, name:String, text:String, kind:String="text"):Long {
        val d=db.addDoc(kb,name,kind)
        val gen=db.importGeneration(d)!!
        check(db.commitImportPage(d,gen,1,1,text.length,listOf(Triple(1,text,floatArrayOf(1f))),text))
        db.importStatus(d,gen,"ready")
        return d
    }

    private fun find(query:String, text:String): Findings {
        val k=db.createKb("demo")
        document(k,"文档.txt",text)
        val row=db.chatById(db.createChat("work","work",null,k))!!
        val s=Library.resolve(db,row)
        check(s.mode=="严格资料" && !s.compare)
        return Knowledge.search(context,db,s,query,emptyList(),"") { floatArrayOf() }
    }
    @Test fun normalizedMatchShouldSurviveLocalExcerpt() {
        val f=find("A17","甲".repeat(380)+"A-17 退货期限为 14 天。")
        check(f.reason.isBlank() && "A-17" in f.usable.single().text)
        val excerpt=ContextBuilder.hits(f.usable,360,PromptPolicy.forMode("work","local").kb,5,f.query).single()
        assertTrue("A17 found as A-17 but lost at start="+excerpt.position+" length="+excerpt.text.length,"A-17" in excerpt.text)
    }
    @Test fun literalMatchControl() {
        val f=find("A-17","甲".repeat(380)+"A-17 退货期限为 14 天。")
        assertTrue("A-17" in ContextBuilder.hits(f.usable,360,PromptPolicy.forMode("work","local").kb,5,f.query).single().text)
    }
    @Test fun comparisonInsideOneDocument() {
        val f=find("不同城市的住宿标准是什么？","不同城市的住宿标准是什么？上海450元，杭州380元。")
        check(f.usable.isNotEmpty())
        assertTrue("One relevant document blocked: "+f.reason,f.reason.isBlank())
    }
    @Test fun weakOverlapShouldNotBeEnoughForStrictMode() {
        val f=find("退款期限","年度安全培训的报名期限为三天。")
        assertTrue("Unrelated deadline accepted. Signals="+f.usable.map{it.signal},f.reason.isNotBlank())
    }
    @Test fun checkNumericClaimCapability() {
        val hits=listOf(Hit(1,"doc",1,"退款期为 7 天",1f))
        check(Knowledge.checkQuotes("“退款期为 30 天”[1]",hits).isNotBlank())
        assertTrue("No warning for 30 vs 7 with valid citation",Knowledge.checkQuotes("退款期为 30 天[1]",hits).isNotBlank())
    }
    @Test fun csvFiltersShouldNotReadGeneratedRowNumbers() {
        val k=db.createKb("demo")
        val file=File(context.cacheDir,"values.csv").apply { writeText("组别,金额\n甲,10\n乙,20") }
        val text=Extract.extract(context,file,"csv").single().second
        val d=db.docById(document(k,"values.csv",text,"csv"))!!
        check("合计 30" in ColumnStats.compute(db,d,"2","",""))
        check("合计 20" in ColumnStats.compute(db,d,"2","乙",""))
        val r=ColumnStats.compute(db,d,"2","2","")
        assertTrue("Expect 20, got "+r.replace("\n"," / "),"合计 20" in r)
    }
    @Test fun unreferencedPrivateCandidateShouldNotBeExported() {
        val a=db.createKb("A")
        val b=db.createKb("B")
        db.setSetting("private_"+b,"1")
        document(a,"A.txt","火星标准 A PUBLIC_A")
        document(b,"B.txt","火星标准 B PRIVATE_B")
        val id=db.createChat("work","work",null,a,"["+a+","+b+"]")
        val row=db.chatById(id)!!
        val s=Library.resolve(db,row)
        check(s.local)
        Library.record(db,s)
        val f=Knowledge.search(context,db,s,"火星标准",emptyList(),"") {floatArrayOf()}
        val msg="答复 [1]"
        val json=Knowledge.refs(f,listOf(f.usable.first{it.kbId==a}),msg)
        val refs=Knowledge.references(json)
        check(refs.single{it.getLong("kbId")==a}.getBoolean("used"))
        check(!refs.single{it.getLong("kbId")==b}.getBoolean("sent"))
        val q=db.addMessage(id,"user","火星标准",scopeKey=s.key)
        db.addMessage(id,"assistant",msg,q,"local",json,scopeKey=s.key)
        Projects.save(db,row,db.messages(id).single{it.role=="assistant"},refs)
        val before=Projects.markdown(db,a)
        check("PUBLIC_A" in before)
        Projects.purge(db,b)
        db.deleteKb(b)
        val after=Projects.markdown(db,a)
        assertFalse("PRIVATE_B present before purge="+("PRIVATE_B" in before)+" after purge="+("PRIVATE_B" in after),
            "PRIVATE_B" in before || "PRIVATE_B" in after)
    }
    @Test fun formerOfflineHistoryShouldRequireNewGrantBeforeReuse() {
        // Exercise the same branch and permission policy used by the sender.
        val k=db.createKb("demo")
        document(k,"A.txt","火星标准 A")
        val id=db.createChat("work","demo",null,k)
        val row=db.chatById(id)!!
        val m=db.addCloudModel("chat","demo","https://example.test","sample","mock",null)
        db.setSetting("sel_chat","cloud:"+m)
        db.setSetting("allowed_cloud_"+m,"https://example.test")
        AppNetwork.setOffline(db,true)
        try {
            val s=Library.resolve(db,row)
            check(!ModelPrefs.isCloud(ModelPrefs.forTask(db,s.local,false)))
            val a=JSONArray().put(JSONObject().put("type","file").put("text","OFFLINE_FILE")).toString()
            val q=db.addMessage(id,"user","OFFLINE_TEXT",attachments=a,scopeKey=s.key)
            val reply=db.addMessage(id,"assistant","OFFLINE_ANSWER",q,"local",scopeKey=s.key)
            AppNetwork.setOffline(db,false)
            val now=Library.resolve(db,row)
            val cloud=ModelPrefs.isCloud(ModelPrefs.forTask(db,now.local,false))
            val granted=db.getSetting("allowed_cloud_"+m)=="https://example.test"
            val next=db.addMessage(id,"user","continue",reply,scopeKey=now.key)
            val prepared=ContextPolicy.history(db,row,next,now,true)
            val fitted=ContextPolicy.pack(prepared,PromptPolicy.forMode("work","cloud").history).toString()
            assertTrue(cloud && granted && s.key==now.key)
            assertThrows(IllegalStateException::class.java) { ContextPolicy.history(db,row,q,now,true) }
            assertTrue(ContextPolicy.pack(ContextPolicy.history(db,row,next,now,false),1700).toString().contains("OFFLINE_FILE"))
            db.setSetting("private_"+k,"1")
            check(!ModelPrefs.isCloud(ModelPrefs.forTask(db,Library.resolve(db,row).local,false)))
            assertFalse("Cloud="+cloud+" grant="+granted+" sameScope="+(s.key==now.key)+" prior text="+("OFFLINE_TEXT" in fitted)+" file="+("OFFLINE_FILE" in fitted),
                cloud && granted && "OFFLINE_" in fitted)
        } finally { AppNetwork.setOffline(db,false) }
    }

    @Test fun hashPrefixedTxtRowsSurviveImport() {
        val file=File(context.cacheDir,"orders.txt").apply{writeText("#订单A\n#订单B\n金额100")}
        val texts=mutableListOf<String>()
        Extract.forEachPage(context,file,Extract.kindOf(file.name)){_,_,t -> texts.add(t)}
        val extracted=texts.joinToString("\n")
        assertTrue("Missing order in: "+extracted.replace("\n"," / "),"#订单A" in extracted && "#订单B" in extracted)
    }
    @Test fun missingSourceRestoreNeedsRelink() {
        val k=db.createKb("demo")
        val d=document(k,"a.txt","订单 A")
        val f=File(context.filesDir,"docs/gone.txt")
        f.parentFile!!.mkdirs()
        check(!f.exists())
        val original=File(context.cacheDir,"a.txt").apply { writeText("订单 A") }
        val sha=original.inputStream().use { ImportQueue.digest(it) }
        db.writableDatabase.execSQL("UPDATE library_doc SET digest=? WHERE id=?",arrayOf(sha,d))
        db.setDocSource(d,f.absolutePath)
        db.importStatus(d,db.importGeneration(d)!!,"ready")
        val out=java.io.ByteArrayOutputStream()
        val pass="12345678".toCharArray()
        DataBackup.export(context,db,pass,out)
        DataBackup.preview(context,db,pass,out.toByteArray().inputStream()).use { p ->
            check(p.missing==1)
            DataBackup.restore(context,db,p,true)
        }
        val r=db.docById(d)!!
        assertEquals("ready",r.status)
        assertFalse(File(r.srcPath!!).isFile)
        original.writeText("另一个文件")
        assertThrows(IllegalStateException::class.java) { ImportQueue.relink(context,db,k,d,android.net.Uri.fromFile(original)) }
        original.writeText("订单 A")
        val reattached=ImportQueue.enqueue(context,db,k,android.net.Uri.fromFile(original),"a.txt",recover=d)
        assertEquals(d,reattached)
        assertEquals("订单 A",File(db.docById(d)!!.srcPath!!).readText())
        assertEquals("订单 A",Library.unit(db,d,1).first)
        AppNetwork.setOffline(db,false)
    }
    @Test fun rebuildingAnArchivedDocumentShouldNotReactivateIt() {
        val k=db.createKb("demo")
        val old=document(k,"policy.txt","旧稿")
        val current=document(k,"policy.txt","现行稿")
        val file=File(context.filesDir,"docs/old.txt").apply{parentFile!!.mkdirs();writeText("旧稿")}
        db.setDocSource(old,file.absolutePath)
        db.importStatus(old,db.importGeneration(old)!!,"ready")
        val digest=file.inputStream().use { ImportQueue.digest(it) }
        db.writableDatabase.execSQL("UPDATE library_doc SET archived=1, version='旧版', active_date='2024-01-01',digest=? WHERE id=?",arrayOf(digest,old))
        db.writableDatabase.execSQL("UPDATE library_doc SET version='2', replaces=? WHERE id=?",arrayOf(old,current))
        val row=db.chatById(db.createChat("work","demo",null,k))!!
        check(Library.resolve(db,row).docs==listOf(current))
        val original=db.docById(old)!!
        val stage=Rebuild.begin(db,original,1)
        assertThrows(IllegalStateException::class.java) { Rebuild.begin(db,original,1) }
        val created=db.docById(stage)!!
        assertEquals(original.srcPath,created.srcPath)
        assertEquals(2,db.listDocs(k).size)
        assertEquals("旧稿",Library.unit(db,old,1).first)
        val g=db.importGeneration(created.id)!!
        check(db.commitImportPage(created.id,g,1,1,2,listOf(Triple(1,"新识别",floatArrayOf(1f))),"新识别"))
        db.importStatus(created.id,g,"ready")
        val active=Library.resolve(db,row).docs
        val e=Library.editions(db,k).getValue(old)
        assertTrue(e.archived)
        assertEquals("旧版",e.version)
        assertEquals("2024-01-01",e.date)
        assertEquals("新识别",Library.unit(db,old,1).first)
        assertEquals(listOf(current),active)
        assertNull(db.docById(stage))
        val failed=Rebuild.begin(db,original,0)
        db.importStatus(failed,db.importGeneration(failed)!!,"failed","模拟中断")
        assertNull(db.docById(failed))
        assertEquals("新识别",Library.unit(db,old,1).first)
        assertTrue(file.isFile)
    }

    @Test fun privateNotesRequireExplicitExportAndOldUnsentSourcesNeverExport() {
        val a=db.createKb("public")
        val b=db.createKb("personal")
        val json=JSONArray().put(JSONObject().put("kbId",a).put("quote","SAFE").put("used",true))
            .put(JSONObject().put("kbId",b).put("quote","PRIVATE").put("used",false))
        fun insert() = db.writableDatabase.execSQL("INSERT INTO project_note(kb_id,body,refs,created) VALUES(?,?,?,1)",
            arrayOf(a,"NOTE",json.toString()))
        insert()
        assertFalse(Projects.markdown(db,a,setOf(b)).contains("PRIVATE"))
        json.getJSONObject(1).put("used",true)
        insert()
        assertFalse("PRIVATE" in Projects.markdown(db,a))
        assertTrue("PRIVATE" in Projects.markdown(db,a,setOf(b)))
        assertEquals(2,Projects.copies(db,b))
        Projects.removeCopies(db,b)
        assertEquals(0,Projects.copies(db,b))
        assertFalse("PRIVATE" in Projects.markdown(db,a,setOf(b)))
        db.setSetting("private_$a","1")
        assertTrue(Projects.markdown(db,a).isEmpty())
        assertTrue("SAFE" in Projects.markdown(db,a,setOf(a)))
        db.deleteKb(a)
        assertEquals(2,Projects.orphanNotes(db).size)
    }

    @Test fun interruptedRebuildAndDeleteDoNotResurrectData() {
        val k=db.createKb("k")
        val d=document(k,"a.txt","A")
        val f=File(context.filesDir,"docs/a.txt").apply{parentFile!!.mkdirs();writeText("A")}
        db.setDocSource(d,f.absolutePath)
        db.importStatus(d,db.importGeneration(d)!!,"ready")
        val tmp=Rebuild.begin(db,db.docById(d)!!,0)
        val generation=db.importGeneration(tmp)!!
        db.deleteDoc(d)
        assertNull(db.docById(tmp))
        assertFalse(db.commitImportPage(tmp,generation,1,1,1,emptyList(),"A"))
        assertTrue(db.listDocs(k).isEmpty())
    }

    @Test fun interruptedGenerationIsExcluded() {
        assertEquals("truncated",GenerationState.interrupted(OutputLimitException("limit"),false))
        assertEquals("failed",GenerationState.interrupted(IllegalStateException(),false))
        assertEquals("stopped",GenerationState.interrupted(IllegalStateException(),true))
        val id=db.createChat("chat","sample",null,null)
        val row=db.chatById(id)!!
        val p=db.addMessage(id,"user","ok")
        val a=db.addMessage(id,"assistant","DO_NOT_USE",p,state="truncated")
        val q=db.addMessage(id,"user","again",a)
        val h=ContextPolicy.history(db,row,q,Library.resolve(db,row),false)
        assertEquals(listOf(p),h.rows.map { it.id })
    }

    @Test fun singleSheetFilterDoesNotMatchSpreadsheetCoordinates() {
        val k=db.createKb("data")
        val text="【工作表：订单】\n表格\nA1=名称\tB1=金额\nA2=甲\tB2=10\nA3=乙\tB3=20"
        val d=db.docById(document(k,"data.xlsx",text,"xlsx"))!!
        assertTrue("合计 20" in ColumnStats.compute(db,d,"B","2","订单"))
    }

    @Test fun modelComponentRetryReusesVerifiedBytesWithoutNetwork() {
        val model=Catalog.byId("qwen2vl-2b")!!
        val file=Catalog.file(context,model).apply {parentFile!!.mkdirs();writeText("verified main")}
        val spec=LocalModels.Spec(model.id,model.name,model.fileName,"","",
            "https://example.invalid/",file.length(),Catalog.sha256(file))
        AppNetwork.setOffline(db,true)
        try {
            assertEquals(file,LocalModels.download(context,spec).getOrThrow())
            ModelPrefs.deactivated(db,model)
            assertNull(ModelPrefs.localModel(ModelPrefs.visionSel(db)))
        } finally { AppNetwork.setOffline(db,false);file.delete() }
    }

    @Test fun numbersUnitsAndPolarityAreCheckedPerCitedSentence() {
        val hits=listOf(Hit(1,"A",1,"2026年1月2日 不允许退货，期限为7天，金额90元。",1f))
        assertTrue(ClaimChecks.warnings("2026-01-02 不允许退货，期限为7天，金额90元[1]",hits).isEmpty())
        assertEquals(3,ClaimChecks.warnings("2025-01-02 允许退货，期限为7小时[1]",hits).size)
    }

    @Test fun markdownAndTextPreserveHeadingLines() {
        listOf("md","txt").forEach { ext ->
            val f=File(context.cacheDir,"headers.$ext")
            val all="# A\n# B\n"+"#标题".repeat(85)+"\n尾行"
            f.writeText(all)
            val result=mutableListOf<String>()
            Extract.forEachPage(context,f,"text"){_,_,v -> result.add(v)}
            assertEquals(all,result.joinToString("\n"))
        }
    }

    @Test fun semanticVariantsShareOneSearchWithoutMixingScopes() {
        val k=db.createKb("active")
        val ignored=db.createKb("other")
        for(kb in listOf(k,ignored)) {
            val d=db.addDoc(kb,"doc","text")
            val g=db.importGeneration(d)!!
            db.commitImportPage(d,g,1,1,3,listOf(Triple(1,"甲",floatArrayOf(1f,0f)), Triple(2,"乙",floatArrayOf(0f,1f))),"甲乙")
            db.writableDatabase.execSQL("UPDATE library_doc SET profile=? WHERE id=?",arrayOf(Library.PROFILE,d))
            db.importStatus(d,g,"ready")
        }
        val qs=listOf("A" to floatArrayOf(1f,0f),"B" to floatArrayOf(0f,1f))
        val hits=Hybrid.searchBatch(db,listOf(k),qs,mapOf(k to 5),16,null,false)
        assertEquals(listOf("甲","乙"),hits.map { it.text })
        assertTrue(hits.all { it.kbId==k && it.dense>0.99f })
    }

    @Test fun restore050AsDeviceOnlyAndRoundTripNewHistory() {
        val pass="SampleOnly123".toCharArray()
        val fixture=requireNotNull(javaClass.getResourceAsStream("/upgrade050.ophelia"))
        fixture.use { input ->
            DataBackup.preview(context,db,pass,input).use { DataBackup.restore(context,db,it) }
        }
        val row=db.listChats("work").single()
        val original=db.messages(row.id).single()
        assertEquals("LEGACY050",original.content)
        assertTrue(original.deviceOnly)
        assertTrue(AppNetwork.offline(db))
        AppNetwork.setOffline(db,false)
        val src=Library.resolve(db,row)
        val next=db.addMessage(row.id,"user","new",original.id,scopeKey=src.key)
        assertTrue(ContextPolicy.history(db,row,next,src,true).rows.isEmpty())
        val out=java.io.ByteArrayOutputStream()
        DataBackup.export(context,db,pass,out)
        DataBackup.preview(context,db,pass,out.toByteArray().inputStream()).use { DataBackup.restore(context,db,it) }
        assertEquals(listOf(true,false),db.messages(row.id).map { it.deviceOnly })
        AppNetwork.setOffline(db,false)
    }

    @Test fun explicitComparisonStillNeedsMoreThanOneDocument() {
        val k=db.createKb("one")
        document(k,"order","不同城市住宿标准为 300 和 400 元。")
        val id=db.createChat("work","test",null,k)
        db.setSetting("compare_$id","1")
        val s=Library.resolve(db,db.chatById(id)!!)
        val f=Knowledge.search(context,db,s,"不同城市住宿标准",emptyList(),""){ floatArrayOf() }
        assertTrue(f.compare && "两份" in f.reason)
    }

    @Test fun localMessageEditsAndCopiesRemainLocal() {
        val c=db.createChat("chat","hi",null,null)
        val q=db.addMessage(c,"user","before")
        AppNetwork.setOffline(db,true)
        db.updateMessageContent(q,"LOCAL_EDIT")
        AppNetwork.setOffline(db,false)
        assertTrue(db.messages(c).single().deviceOnly)
        val row=db.chatById(c)!!
        val copy=db.branchChat(row,q)
        assertTrue(db.messages(copy).single().deviceOnly)
        assertThrows(IllegalStateException::class.java) { ContextPolicy.history(db,row,q,Library.resolve(db,row),true) }
    }
}
