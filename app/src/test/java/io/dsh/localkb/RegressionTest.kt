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
class RegressionTest {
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
    private fun chat() = db.createChat("chat", "test", null, null)
    private fun attachment(file: File) = JSONArray().put(JSONObject().put("path", file.absolutePath).put("type", "image")).toString()
    private fun file(name: String): File = File(context.filesDir, "attachments/$name").apply { parentFile!!.mkdirs(); writeText("fixture") }

    @Test fun treeDeletionKeepsSiblingAndSharedAttachments() {
        val c = chat()
        val first = db.addMessage(c, "user", "root")
        val owned = file("owned"); val shared = file("shared"); val sibling = file("sibling")
        val a = db.addMessage(c, "assistant", "A", first, attachments = attachment(owned))
        db.addMessage(c, "user", "A-child", a, attachments = attachment(shared))
        val b = db.addMessage(c, "assistant", "B", first, attachments = attachment(sibling))
        val other = chat()
        db.addMessage(other, "user", "shared", attachments = attachment(shared))
        assertEquals(2, db.deleteMessageTree(c, a))
        assertFalse(owned.exists()); assertTrue(shared.exists()); assertTrue(sibling.exists())
        assertEquals(listOf(first, b), db.messages(c).map { it.id })
        db.deleteChat(other)
        assertFalse(shared.exists())
        assertEquals(0, db.deleteMessageTree(c, a))
    }
    @Test fun deletionNeverTouchesFilesOutsideAttachmentDirectory() {
        val outside = File(context.filesDir, "outside").apply { writeText("keep") }
        val c = chat()
        val id = db.addMessage(c, "user", "file", attachments = attachment(outside))
        db.deleteMessage(id)
        assertTrue(outside.exists())
    }
    @Test fun editInvalidatesDerivedMemoryAndRejectsDelayedWrites() {
        val c = chat(); val id = db.addMessage(c, "user", "old")
        val revision = db.chatRevision(c)
        db.addTurnMemory(c, id, "memory", floatArrayOf(1f), revision)
        db.addSummary(c, id, "summary", revision)
        assertEquals(1, db.listTurnMemories(c).size)
        db.updateMessageContent(id, "new")
        assertTrue(db.listTurnMemories(c).isEmpty()); assertNull(db.latestSummary(c))
        db.addTurnMemory(c, id, "stale", floatArrayOf(1f), revision)
        db.addSummary(c, id, "stale", revision)
        assertTrue(db.listTurnMemories(c).isEmpty()); assertNull(db.latestSummary(c))
        db.deleteChat(c)
        db.addSummary(c, id, "deleted", db.chatRevision(c))
        assertNull(db.latestSummary(c))
    }
    @Test fun messageCannotAttachToDeletedOrDifferentChat() {
        val a = chat(); val b = chat(); val parent = db.addMessage(a, "user", "a")
        assertThrows(android.database.sqlite.SQLiteException::class.java) { db.addMessage(b, "assistant", "bad", parent) }
        db.deleteChat(a)
        assertThrows(android.database.sqlite.SQLiteException::class.java) { db.addMessage(a, "user", "late") }
    }
    @Test fun branchContainsOnlyAncestorsAndCopiesConfiguration() {
        val book = db.createLorebook("world")
        val c = chat(); db.setChatLorebooks(c, listOf(book)); db.setSetting("gen_chat_$c", "fixture")
        db.updateChatBg(c, "/background", 3, 40)
        val root = db.addMessage(c, "user", "root")
        db.addMessage(c, "assistant", "sibling", root)
        val target = db.addMessage(c, "assistant", "target", root)
        db.addMessage(c, "user", "future", target)
        val copy = db.branchChat(db.chatById(c)!!, target)
        assertEquals(listOf("root", "target"), db.messages(copy).map { it.content })
        assertEquals(listOf(book), db.chatLoreIds(copy))
        assertEquals("fixture", db.getSetting("gen_chat_$copy"))
        assertEquals(3, db.chatById(copy)!!.bgBlur)
    }
    @Test fun importPageIsAtomicIdempotentAndRejectsPreviousGeneration() {
        val kb = db.createKb("fixture"); val doc = db.addDoc(kb, "doc", "txt")
        val generation = db.importGeneration(doc)!!
        val chunks = listOf(Triple(1, "hello", floatArrayOf(1f)))
        assertTrue(db.commitImportPage(doc, generation, 1, 2, 5, chunks))
        assertTrue(db.commitImportPage(doc, generation, 1, 2, 5, chunks))
        assertEquals(1, db.chunkCount(kb)); assertEquals("hello", db.documentText(doc, 1))
        db.resetImport(doc)
        assertEquals(0, db.chunkCount(kb))
        assertFalse(db.commitImportPage(doc, generation, 2, 2, 9, chunks))
        db.importStatus(doc, generation, "ready")
        assertEquals("queued", db.docById(doc)!!.status)
    }
    @Test fun localSelectionCannotReuseLegacyCloudConfiguration() {
        val id = db.addCloudModel("chat", "cloud", "https://example.test/v1", "secret", "model", null)
        db.setSetting("llm_base", "https://old.test"); db.setSetting("llm_key", "old-secret"); db.setSetting("llm_model", "old")
        ModelPrefs.setSel(db, ModelPrefs.KEY_CHAT, "cloud:$id")
        assertNotNull(Llm.loadConfig(db))
        ModelPrefs.setSel(db, ModelPrefs.KEY_CHAT, ModelPrefs.DEFAULT_CHAT)
        assertNull(Llm.loadConfig(db))
        ModelPrefs.setSel(db, ModelPrefs.KEY_VISION, ModelPrefs.DEFAULT_VISION)
        assertNull(Vision.loadConfig(db))
        val raw = db.readableDatabase.rawQuery("SELECT api_key FROM cloud_model WHERE id=?", arrayOf(id.toString()))
            .use { it.moveToFirst(); it.getString(0) }
        assertFalse(raw.contains("secret")); assertEquals("secret", db.cloudModelById(id)!!.apiKey)
    }
    @Test fun oldSchemaUpgradeCreatesTablesBeforeAddingColumnsAndPreservesRows() {
        db.close(); context.deleteDatabase("localkb.db")
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("localkb.db"), null).use { old ->
            old.execSQL("CREATE TABLE kb(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT NOT NULL,created_at INTEGER NOT NULL)")
            old.execSQL("CREATE TABLE doc(id INTEGER PRIMARY KEY AUTOINCREMENT,kb_id INTEGER NOT NULL,name TEXT NOT NULL,pages INTEGER NOT NULL DEFAULT 0,chars INTEGER NOT NULL DEFAULT 0,status TEXT NOT NULL DEFAULT 'pending',created_at INTEGER NOT NULL)")
            old.execSQL("CREATE TABLE chunk(id INTEGER PRIMARY KEY AUTOINCREMENT,kb_id INTEGER NOT NULL,doc_id INTEGER NOT NULL,page INTEGER NOT NULL,text TEXT NOT NULL,emb BLOB NOT NULL)")
            old.execSQL("CREATE TABLE setting(k TEXT PRIMARY KEY,v TEXT)")
            old.execSQL("INSERT INTO kb(name,created_at) VALUES('preserved',1)")
            old.version = 1
        }
        db = Db(context, cipher)
        assertEquals("preserved", db.listKbs().single().name)
        val c = chat(); val id = db.addMessage(c, "user", "upgraded")
        assertEquals(id, db.historyTo(c, id).single().id)
        assertEquals(20, db.readableDatabase.version)
        assertNotNull(db.chatRevision(c))
    }
    @Test fun ancestorTraversalExcludesSiblingAndFutureAndHandlesCycles() {
        fun row(id: Long, parent: Long?) = MessageRow(id, 1, "user", "$id", 0, parent)
        val rows = listOf(row(1, null), row(2, 1), row(3, 1), row(4, 3))
        assertEquals(listOf(1L,3L), MessageGraph.ancestors(rows,3).map { it.id })
        assertEquals(setOf(3L,4L), MessageGraph.descendants(rows,3))
        assertEquals(2, MessageGraph.ancestors(listOf(row(1,2),row(2,1)),1).size)
    }
    @Test fun contextRetainsAttachmentsAndCitationsUseClippedText() {
        val row = MessageRow(1,1,"user","question",0,attachments="""[{"type":"file","name":"a.txt","text":"stored file"}]""")
        assertTrue(ContextBuilder.message(row).contains("stored file"))
        val hits = ContextBuilder.hits(listOf(Hit(1,"doc",1,"a".repeat(2000),1f), Hit(2,"doc2",2,"b".repeat(2000),1f)),100,300,1)
        assertEquals(1,hits.size); assertTrue(hits.single().text.length <= 100)
    }
    @Test fun chineseNumbersHandleLargeGroupsFullWidthAndUnicodeDigits() {
        assertEquals("十万",TextNormalizer.normalize("100000"))
        assertEquals("十二万三千四百五十六",TextNormalizer.normalize("123456"))
        assertEquals("一亿零一",TextNormalizer.normalize("100000001"))
        assertEquals("一点五",TextNormalizer.normalize("１.５"))
        assertEquals("十二",TextNormalizer.normalize("١٢"))
        assertEquals("二零二六年",TextNormalizer.normalize("2026年"))
    }
    @Test fun rtfDecodesUnicodeAndAnsiAndSkipsMetadata() {
        assertEquals("中文", RtfText.decode("""{\rtf1\ansi\uc1 \u20013?\u25991?}""".toByteArray()).trim())
        assertEquals("你好", RtfText.decode("""{\rtf1\ansi\ansicpg936 \'c4\'e3\'ba\'c3}""".toByteArray()).trim())
        val text = RtfText.decode("""{\rtf1{\fonttbl hidden}visible\par next}""".toByteArray())
        assertFalse(text.contains("hidden")); assertTrue(text.contains("visible")); assertTrue(text.contains("next"))
    }
    private fun zip(entries: Map<String,String>): File {
        val f = File.createTempFile("ophelia-fixture", ".zip", context.cacheDir)
        ZipOutputStream(f.outputStream()).use { out -> entries.forEach { (name,text) ->
            out.putNextEntry(ZipEntry(name)); out.write(text.toByteArray()); out.closeEntry()
        } }
        return f
    }
    @Test fun xlsxReadsRealSheetRelationshipsSharedStringsCoordinatesAndCachedFormulas() {
        val f = zip(mapOf(
            "xl/workbook.xml" to """<workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Sheet B" r:id="r2"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships><Relationship Id="r2" Target="worksheets/sheet9.xml"/></Relationships>""",
            "xl/sharedStrings.xml" to """<sst><si><t>中文文本</t></si></sst>""",
            "xl/worksheets/sheet9.xml" to """<worksheet><sheetData><row><c r="C4" t="s"><v>0</v></c><c r="D4"><f>1+2</f><v>3</v></c><c r="F4" t="inlineStr"><is><t>inline</t></is></c></row></sheetData></worksheet>"""
        ))
        try {
            val text = DocumentFormats.xlsx(f).single().second
            assertTrue(text.contains("C4=中文文本")); assertTrue(text.contains("D4=3")); assertTrue(text.contains("F4=inline"))
        } finally { f.delete() }
    }
    @Test fun epubRespectsSpineAndNormalizesRelativeEncodedPaths() {
        val f = zip(mapOf(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path='OPS/book.opf'/></rootfiles></container>""",
            "OPS/book.opf" to """<package><manifest><item id='a' href='text/../a%20b.xhtml'/><item id='b' href='b.xhtml'/></manifest><spine><itemref idref='b'/><itemref idref='a'/></spine></package>""",
            "OPS/a b.xhtml" to "<html><body><p>second</p></body></html>",
            "OPS/b.xhtml" to "<html><head><title>hidden</title></head><body><p>first</p></body></html>"
        ))
        try { assertEquals(listOf("first","second"),DocumentFormats.epub(f).map { it.second }) } finally { f.delete() }
        assertThrows(IllegalArgumentException::class.java) { DocumentFormats.resolve("book.opf","../escape") }
    }

    @Test fun loreEntriesUseTheirOwnDepthAndDisabledEntriesStayDisabled() {
        val c = chat(); GenParamsStore.setSticky(db, false)
        val book = db.createLorebook("fixture")
        db.addLoreEntry(book, "shallow", "must-not-appear", MODE_KEYWORD, keys="old-key", scanDepth=0)
        db.addLoreEntry(book, "deep", "must-appear", MODE_KEYWORD, keys="old-key", scanDepth=3)
        db.addLoreEntry(book, "disabled", "disabled-content", enabled=false)
        val history = listOf(MessageRow(1,c,"user","old-key",0))
        val block = lorebookBlock(context,db,c,listOf(book),"new-query",history).orEmpty()
        assertFalse(block.contains("must-not-appear")); assertTrue(block.contains("must-appear"))
        assertFalse(block.contains("disabled-content"))
    }
    @Test fun incompleteVoicePackIsRejected() {
        val dir = File(context.cacheDir,"voice-test").apply { mkdirs() }
        File(dir,"meta.properties").writeText("ref_seq_len=1\nref_bert_dim=1024\nssl_len=1\nref_audio_len=1\n")
        File(dir,"vits_fp32.onnx").writeBytes(byteArrayOf(1))
        assertTrue(VoicePackValidator.errors(dir).any { it.contains("t2s_encoder") })
        File(dir,"ref").mkdirs()
        for (name in listOf("t2s_encoder_fp32.onnx","t2s_first_stage_decoder_fp32.onnx","t2s_stage_decoder_fp32.onnx"))
            File(dir,name).writeBytes(byteArrayOf(1))
        for ((name,size) in mapOf("ref_seq.i64" to 8,"ref_bert.f32" to 4096,"ssl.f32" to 3072,"ref_audio.f32" to 4))
            File(dir,"ref/$name").writeBytes(ByteArray(size))
        assertTrue(VoicePackValidator.errors(dir).isEmpty())
        File(dir,"ref/ref_audio.f32").writeBytes(byteArrayOf(1))
        assertTrue(VoicePackValidator.errors(dir).any { it.contains("ref_audio") })
        dir.deleteRecursively()
    }


    @Test fun version19UpgradePreservesMessagesAndEncryptsLegacyCredentials() {
        val c = chat(); val id = db.addMessage(c,"user","preserve")
        db.addSummary(c,id,"old summary"); db.addTurnMemory(c,id,"old memory",floatArrayOf(1f))
        val model = db.addCloudModel("chat","legacy","https://example.test","temporary","model",null)
        db.writableDatabase.execSQL("UPDATE cloud_model SET api_key='plaintext-key' WHERE id=?",arrayOf(model))
        db.writableDatabase.execSQL("DELETE FROM setting WHERE k='credentials_encrypted_v1'")
        db.writableDatabase.version = 19
        db.close()
        db = Db(context,cipher)
        assertEquals("preserve",db.messages(c).single().content)
        assertNull(db.latestSummary(c)); assertTrue(db.listTurnMemories(c).isEmpty())
        assertEquals("plaintext-key",db.cloudModelById(model)!!.apiKey)
        val stored = db.readableDatabase.rawQuery("SELECT api_key FROM cloud_model WHERE id=?",arrayOf(model.toString()))
            .use { it.moveToFirst(); it.getString(0) }
        assertTrue(stored.startsWith("test:"))
    }


    @Test fun retrievalHonorsEachKnowledgeBaseQuotaAndSharesScoring() {
        val a=db.createKb("a"); val b=db.createKb("b")
        val da=db.addDoc(a,"doc-a","txt"); val dbid=db.addDoc(b,"doc-b","txt")
        db.addChunks(a,da,listOf(Triple(1,"苹果水果",floatArrayOf(1f)),Triple(2,"苹果",floatArrayOf(0.9f)),Triple(3,"水果",floatArrayOf(0.8f))))
        db.addChunks(b,dbid,listOf(Triple(1,"苹果",floatArrayOf(0.7f)),Triple(2,"水果",floatArrayOf(0.6f))))
        Hybrid.invalidate(a); Hybrid.invalidate(b)
        val hits=Hybrid.searchMulti(db,listOf(a,b),"苹果",floatArrayOf(1f),mapOf(a to 1,b to 1),8)
        assertEquals(2,hits.size); assertEquals(setOf(da,dbid),hits.map { it.docId }.toSet())
        assertEquals(Hybrid.search(db,a,"苹果",floatArrayOf(1f),2),
            Hybrid.searchMulti(db,listOf(a),"苹果",floatArrayOf(1f),mapOf(a to 2),2))
    }

}
