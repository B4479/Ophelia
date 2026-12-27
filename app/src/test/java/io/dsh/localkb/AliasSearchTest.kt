package io.dsh.localkb

import android.content.Context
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
class AliasSearchTest {
    private lateinit var context:Context
    private lateinit var db:Db
    private var kb=0L
    @Before fun open() {
        context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("localkb.db")
        db=Db(context,object:CredentialCipher{
            override fun encrypt(value:String)=value
            override fun decrypt(value:String)=value
        })
        kb=db.createKb("Test")
    }
    @After fun close(){ db.close(); context.deleteDatabase("localkb.db") }

    private fun add(body:String,group:Long=kb):Long {
        val doc=db.addDoc(group,"文档-$group","text")
        db.addChunks(group,doc,listOf(Triple(1,body,floatArrayOf())))
        db.importStatus(doc,db.importGeneration(doc)!!,"ready")
        return doc
    }
    private fun find(q:String,k:Long=kb)=Hybrid.search(db,k,q,floatArrayOf(),10)

    @Test fun aliasesWorkWithoutVectorModelInBothDirections() {
        val pairs=listOf("西红柿" to "番茄","电脑" to "计算机","土豆" to "马铃薯",
            "人工智能" to "AI","OCR" to "光学字符识别","语音合成" to "TTS",
            "快递单号" to "运单号","营业时间" to "营业时段","邮编" to "邮政编码",
            "售后" to "售后服务","机票" to "飞机票","cpu" to "中央处理器")
        for((a,b) in pairs+pairs.map { it.second to it.first }) {
            val lib=db.createKb("$a-$b")
            val doc=add("资料说明。$b。",lib)
            val h=find(a,lib).first()
            assertEquals(a,doc,h.docId)
            assertTrue(a,Knowledge.useful(h))
            if(!Hybrid.norm(b).contains(Hybrid.norm(a))) assertEquals(a,Hybrid.norm(b),h.synonym)
        }
    }
    @Test fun everyBuiltInPairRoundTripsWithoutEmbedding() {
        val cases=Synonyms.builtIn.flatMap { (word,aliases) -> aliases.map { word to it } }
        assertEquals(218,cases.size)
        val report=java.io.File("build/reports/knowledge").apply { mkdirs() }
            .resolve("all-aliases-"+android.os.Build.VERSION.SDK_INT+".tsv")
        report.bufferedWriter().use { out ->
            out.appendLine("query\tsource\tmatch\tuseful")
            for((query,word) in cases) {
                val label="$query -> $word"
                val library=db.createKb("Scope")
                val doc=add("试验资料。$word。",library)
                val hit=find(query,library).singleOrNull()
                assertEquals(label,doc,hit?.docId)
                assertTrue(label,Knowledge.useful(hit!!))
                if(query in word) {
                    assertEquals(label,4,hit.signal)
                    assertNull(label,hit.synonym)
                } else assertEquals(label,word,hit.synonym)
                out.appendLine("$query\t$word\t${hit.synonym ?: "literal"}\ttrue")
            }
        }
    }

    @Test fun preserveTermsThatLookLikeRequestWordsOrQuestionParticles() {
        add("搜寻引擎的使用说明")
        for(q in listOf("搜索引擎","搜索引擎是什么？","请问搜索引擎是什么？","搜索搜索引擎","请问搜索引擎的使用说明")) {
            assertEquals(q,"搜寻引擎",find(q).single().synonym)
        }
        Synonyms.save(db,kb,Synonyms.Vocabulary(true,"查找记录=检索历史\n网吧=网络咖啡厅"))
        add("网络咖啡厅")
        add("检索历史")
        assertEquals("网络咖啡厅",find("网吧").single().synonym)
        assertEquals("检索历史",find("请问查找记录呢").single().synonym)
    }

    @Test fun retainsFullOriginalAndPositionsNearEnd() {
        val doc=add("甲".repeat(390)+"。番茄保存方法为避光放置。")
        val alias=find("西红柿怎么保存").single()
        assertEquals("番茄",alias.synonym)
        val clip=ContextBuilder.excerpt(alias,"西红柿怎么保存",64)
        assertTrue(clip.text.contains("番茄保存方法"))
        assertEquals(clip.text,alias.text.substring(clip.position,clip.position+clip.text.length))
        assertEquals(doc,clip.docId)
        val f=Findings(listOf(alias),listOf(alias),false,"","","西红柿怎么保存",1)
        val ref=Knowledge.references(Knowledge.refs(f,listOf(clip),"答案 [1]")).single()
        assertEquals("同义词 · 番茄",ref.getString("match"))
        assertEquals(clip.text,ref.getString("quote"))
    }
    @Test fun directHitsWinAndPinnedHitsStillLead() {
        val aliasDoc=add("番茄")
        val direct=add("西红柿的种植说明")
        val both=find("西红柿")
        assertEquals(listOf(direct,aliasDoc),both.map { it.docId })
        val s=Sources(listOf(kb),listOf(aliasDoc,direct),"",false,"搜原文",false,emptySet(),setOf(both.last().chunkId))
        fun hits(source:Sources)=Hybrid.searchMulti(db,listOf(kb),"西红柿",floatArrayOf(),mapOf(kb to 10),10,source)
        assertEquals(aliasDoc,hits(s).first().docId)
        assertEquals(direct,hits(s.copy(excluded=s.pins)).single().docId)
        assertEquals(direct,hits(s.copy(docs=listOf(direct))).single().docId)
    }
    @Test fun avoidsRelatedConceptsIdentifiersAndQuotedTerms() {
        add("定金 退货 番茄 计算机 email 预付款 退款")
        listOf("订金","西红柿酱","“西红柿”","电脑A17","AI","人工智能","西红柿价格")
            .forEach { q -> assertFalse(q,find(q).any(Knowledge::useful)) }
        assertNull(Synonyms.plan(Synonyms.Vocabulary(),"退货"))
        assertNull(Synonyms.plan(Synonyms.Vocabulary(),"退款"))
        assertTrue(find("请问西红柿是什么？").any { it.synonym=="番茄" })
    }
    @Test fun customTermsStayWithinLibraryAcrossSearchVariants() {
        val b=db.createKb("B")
        val d=add("北斗工程")
        add("北斗工程",b)
        Synonyms.save(db,kb,Synonyms.Vocabulary(false,"星舟项目=北斗工程"))
        assertEquals(d,find("星舟项目").single().docId)
        val groups=listOf(kb,b)
        val hits=Hybrid.searchBatch(db,groups,listOf("星舟项目" to floatArrayOf(),"什么是星舟项目" to floatArrayOf()),
            groups.associateWith { 10 },10,null,false)
        assertEquals(listOf(d,d),hits.map { it.docId })
        assertTrue(find("星舟项目",b).isEmpty())
        val other=add("银河工程",b)
        add("银河工程",kb)
        Synonyms.save(db,b,Synonyms.Vocabulary(true,"星舟项目=银河工程"))
        val scoped=Hybrid.searchMulti(db,groups,"星舟项目",floatArrayOf(),groups.associateWith { 10 },10)
        assertEquals(mapOf(d to "北斗工程",other to "银河工程"),scoped.associate { it.docId to it.synonym })
        db.deleteKb(kb)
        assertNull(db.getSetting(Synonyms.key(kb)))
    }
    @Test fun canDisableOrOverrideTheBuiltInDictionary() {
        add("马铃薯")
        val alt=add("地蛋")
        Synonyms.save(db,kb,Synonyms.Vocabulary(false))
        assertTrue(find("土豆").isEmpty())
        Synonyms.save(db,kb,Synonyms.Vocabulary(true,"土豆，地蛋"))
        assertEquals(alt,find("土豆").single().docId)
        listOf("退款","土豆=土豆","设备A17=硬件","西红柿=番茄\n番茄=茄子","星舟=*","AI=ai").forEach {
            assertTrue(it,runCatching { Synonyms.save(db,kb,Synonyms.Vocabulary(true,it)) }.isFailure)
        }
        assertEquals(alt,find("土豆").single().docId)
    }

    @Test fun exactWordsTakePrecedenceOverPartialBigramsAndEmbeddedAbbreviations() {
        add("计算方法和手机材料")
        add("人工费用和智能配件")
        add("email 或其他邮件，ai_1 的编号。")
        val long=add("这里有一台电脑")
        val latin=add("email 联系人。"+"甲".repeat(410)+" ＡＩ 计划")
        assertEquals(long,find("计算机").single().docId)
        assertEquals(latin,find("AI").single().docId)
        val hit=find("人工智能").single()
        assertEquals(latin,hit.docId)
        val clip=ContextBuilder.excerpt(hit,"人工智能",40)
        assertTrue(clip.text.contains("ＡＩ"))
        assertFalse(clip.text.contains("email"))
        assertTrue(runCatching { Synonyms.parse("如何=怎样") }.isFailure)
    }

    @Test fun qualifiersAndCaseInsensitiveAliasesAreMatchedTogether() {
        add("计算机有多种元件。")
        add("维修服务为期三年。")
        val price=add("这台 Computer 售价为 5300 元。")
        val warranty=add("计算机提供两年质保。")
        assertEquals(price,find("电脑多少钱").single().docId)
        assertEquals(warranty,find("请问电脑的保修").single().docId)
        assertFalse(find("CPU").any(Knowledge::useful))
        val title=db.addDoc(kb,"email.txt","text")
        db.addChunks(kb,title,listOf(Triple(1,"联系人清单",floatArrayOf())))
        db.importStatus(title,db.importGeneration(title)!!,"ready")
        assertTrue(find("AI").isEmpty())
    }

    @Test fun commonAliasesAndPartiallyOverlappingSynonymsAreDeduplicated() {
        val doc=db.addDoc(kb,"foo","text")
        db.addChunks(kb,doc,List(140) { Triple(it+1,"番茄"+"甲".repeat(it%9)+" 金果$it",floatArrayOf()) })
        db.importStatus(doc,db.importGeneration(doc)!!,"ready")
        Synonyms.save(db,kb,Synonyms.Vocabulary(true,"西红柿=番茄=金果"))
        val result=find("西红柿")
        assertEquals(10,result.size)
        assertEquals(10,result.distinctBy { it.chunkId }.size)
        assertTrue(result.all { it.synonym=="番茄" })
        assertEquals(result.map { it.text.length }.sorted(),result.map { it.text.length })
        val literal=add("这是一颗西红柿，别称番茄")
        assertEquals(literal,find("西红柿").first().docId)
    }

    @Test fun laterEnglishHitsSurviveAWindowOfInvalidIdentifiers() {
        val doc=db.addDoc(kb,"identifiers","text")
        db.addChunks(kb,doc,List(200) { Triple(it+1,"cpu_$it",floatArrayOf()) })
        db.importStatus(doc,db.importGeneration(doc)!!,"ready")
        val valid=add("这里出现了一个独立的 CPU 词项。")
        assertEquals(valid,find("cpu").single().docId)
        assertEquals(valid,find("中央处理器").single().docId)
        assertEquals("cpu",find("中央处理器").single().synonym)
    }

    @Test fun orderedSearchPreservesRepeatsAndCustomQualifiersAcrossLibraries() {
        val other=db.createKb("Other")
        val custom=Synonyms.Vocabulary(true,"主题曲=啦啦啦\n查资料=查找资料")
        for(group in listOf(kb,other)) {
            Synonyms.save(db,group,custom)
            add("啦啦，啦，价格为 30 元",group)
            add("查找与资料，价格为 5 元",group)
        }
        val lyric=add("活动歌单中包含啦啦啦，价格为 20 元",other)
        val guide=add("查找资料的价格为 10 元",kb)
        fun multi(q:String)=Hybrid.searchMulti(db,listOf(kb,other),q,floatArrayOf(),mapOf(kb to 5,other to 5),5)
        assertEquals(lyric,multi("主题曲").single().docId)
        assertEquals(lyric,multi("主题曲多少钱").single().docId)
        assertEquals(guide,multi("查资料价格").single().docId)
        assertEquals(guide,find("查资料").single().docId)
    }

    @Test fun openingAloneDoesNotEstablishTheClosingTime() {
        add("本店营业时间从早上八点开始。")
        add("营业时间会有调整。办公室会议在 9:30-10:45 举行。")
        add("关门时请注意安全。")
        val schedule=add("本店营业时间为早上八点到晚上九点。")
        val clock=add("营业时段 09:30–18:00")
        val direct=add("本店晚上九点打烊。")
        val hits=find("请问几时打烊？")
        assertEquals(direct,hits.first().docId)
        assertEquals(setOf(schedule,clock,direct),hits.map { it.docId }.toSet())
        assertEquals(setOf(schedule,clock,direct),find("何时关门").map { it.docId }.toSet())
        assertEquals(setOf(schedule,clock),find("几点开门").map { it.docId }.toSet())
        Synonyms.save(db,kb,Synonyms.Vocabulary(false))
        assertFalse(find("几时打烊").any { it.synonym!=null })
    }
}
