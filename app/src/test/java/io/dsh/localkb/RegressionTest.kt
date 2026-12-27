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
        assertEquals(0, db.chunkCount(kb)); assertEquals("hello",db.documentText(doc,1))
        db.importStatus(doc,generation,"ready")
        assertEquals(1,db.chunkCount(kb))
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
        assertEquals(24, db.readableDatabase.version)
        assertNotNull(db.chatRevision(c))
    }
    @Test fun ancestorTraversalExcludesSiblingAndFutureAndHandlesCycles() {
        val c = chat()
        val root = db.addMessage(c, "user", "root")
        db.addMessage(c, "assistant", "sibling", root)
        val target = db.addMessage(c, "assistant", "target", root)
        db.addMessage(c, "user", "future", target)
        assertEquals(listOf(root,target), db.historyIdsTo(c, target))
        assertEquals(2, db.deleteMessageTree(c,target))
        val cycle = db.addMessage(c, "assistant", "cycle", root)
        db.writableDatabase.execSQL("UPDATE message SET parent_id=? WHERE id=?", arrayOf(cycle, root))
        assertEquals(listOf(root,cycle), db.historyIdsTo(c, cycle))
        assertEquals(3, db.deleteMessageTree(c, cycle))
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
        db.setDocStatus(da,"ready");db.setDocStatus(dbid,"ready")
        val hits=Hybrid.searchMulti(db,listOf(a,b),"苹果",floatArrayOf(1f),mapOf(a to 1,b to 1),8)
        assertEquals(2,hits.size); assertEquals(setOf(da,dbid),hits.map { it.docId }.toSet())
        assertEquals(Hybrid.search(db,a,"苹果",floatArrayOf(1f),2),
            Hybrid.searchMulti(db,listOf(a),"苹果",floatArrayOf(1f),mapOf(a to 2),2))
    }


    @Test fun logsDropTextAndUpgradePurgesOldExtractsWithoutLosingHistory() {
        val c = chat()
        val id = db.addMessage(c, "user", "原文")
        db.writableDatabase.execSQL("INSERT INTO debug_log(kind,message_id,detail,created_at) VALUES('send',?,'旧摘录',1)", arrayOf(id))
        db.writableDatabase.version = 20
        db.close()
        db = Db(context, cipher)
        assertNull(db.listLogs().single().detail)
        assertEquals("原文", db.messages(c).single().content)
        for (event in listOf("send", "regenerate", "switch_model", "edit", "delete")) {
            db.log(event, id, null, "附件中的内容")
        }
        db.deleteChat(c)
        assertTrue(db.listLogs().all { it.detail == null })
    }

    @Test fun regenerateRequiresTheOriginalQuestionEvenAfterReparentAndBranch() {
        val c = chat()
        val first = db.addMessage(c, "user", "第一问")
        val a = db.addMessage(c, "assistant", "第一答", first)
        val q = db.addMessage(c, "user", "第二问", a)
        val b = db.addMessage(c, "assistant", "第二答", q)
        assertEquals(q, db.questionForReply(c, b)?.id)
        assertNull(db.questionForReply(chat(), b))
        db.deleteMessage(q)
        assertNull(db.questionForReply(c, b))
        db.deleteMessage(a)
        assertEquals(first, db.messages(c).last().parentId)
        assertNull(db.questionForReply(c, b))
        val branch = db.branchChat(db.chatById(c)!!, b)
        assertNull(db.questionForReply(branch, db.messages(branch).last().id))
    }

    @Test fun longBranchUsesPagedBodiesAndFindsQuestionOutsideUiWindow() {
        val c = chat()
        val q = db.addMessage(c, "user", "outside")
        val sibling = db.addMessage(c, "assistant", "sibling", q)
        var end = q
        db.writableDatabase.beginTransaction()
        try {
            repeat(3000) {
                end = db.addMessage(c, if (it % 2 == 0) "assistant" else "user", "长内容".repeat(128), end)
            }
            db.writableDatabase.setTransactionSuccessful()
        } finally { db.writableDatabase.endTransaction() }
        val ids = db.historyIdsTo(c, end)
        assertEquals(3001, ids.size)
        assertFalse(sibling in ids)
        assertEquals(q, ids.first())
        assertEquals(end, ids.last())
        val recent = db.messages(c, 100)
        val older = db.messages(c, 100, recent.first().id)
        assertEquals(200, (older + recent).distinctBy { it.id }.size)
        assertEquals(recent, db.messagesByIds(c, ids.takeLast(100)))
        val lastReply = db.addMessage(c, "assistant", "new", q)
        assertEquals("outside", db.questionForReply(c, lastReply)?.content)
        assertEquals(listOf(q, lastReply), db.historyIdsTo(c, lastReply))
    }

    @Test fun onlyEditedTurnAndSummariesOnThatPathExpire() {
        val c = chat()
        val q = db.addMessage(c, "user", "q")
        val sibling = db.addMessage(c, "assistant", "other", q)
        val a = db.addMessage(c, "assistant", "a", q)
        val next = db.addMessage(c, "user", "new", a)
        val b = db.addMessage(c, "assistant", "b", next)
        for (id in listOf(sibling, a, b)) db.addTurnMemory(c, id, "turn", floatArrayOf(1f))
        db.addSummary(c, a, "summary")
        db.updateMessageContent(sibling, "edited")
        assertEquals("summary", db.latestSummary(c)?.text)
        assertEquals(setOf(a,b), db.listTurnMemories(c).map { it.messageId }.toSet())
        db.deleteMessage(next)
        assertEquals("summary", db.latestSummary(c)?.text)
        assertEquals(a, db.listTurnMemories(c).single().messageId)
        db.updateMessageContent(q, "change")
        assertNull(db.latestSummary(c))
        assertTrue(db.listTurnMemories(c).isEmpty())
    }

    @Test fun chatChoiceBindsSpecificProviderAndDetectsChanges() {
        val a = db.addCloudModel("chat","A","https://a.test/v1","key","m",null)
        db.addCloudModel("chat","B","https://b.test/v1","key","m",null)
        val choice = ModelPrefs.Choice("cloud:" + a,"https://a.test/v1","m")
        assertEquals(a, ModelPrefs.resolveChat(db, choice.selection, choice)?.id)
        db.updateCloudModel(a, "A", "https://b.test/v1", "key","m", null)
        assertThrows(IllegalStateException::class.java) { ModelPrefs.resolveChat(db, choice.selection, choice) }
        db.deleteCloudModel(a)
        assertThrows(IllegalStateException::class.java) { ModelPrefs.resolveChat(db, choice.selection, choice) }
    }

    @Test fun offlineBlocksHttpBeforeDnsAndRestoresPreferences() {
        val id = db.addCloudModel("chat","cloud","https://example.test","secret","model",null)
        ModelPrefs.setSel(db, ModelPrefs.KEY_CHAT, "cloud:" + id)
        ModelPrefs.setSel(db, ModelPrefs.KEY_VISION, "cloud:" + id)
        var resolved = false
        val client = AppNetwork.client().dns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> {
                resolved = true
                error("unexpected request")
            }
        }).build()
        AppNetwork.setOffline(db, true)
        assertFalse(ModelPrefs.isCloud(ModelPrefs.chatSel(db)))
        assertFalse(ModelPrefs.isCloud(ModelPrefs.visionSel(db)))
        assertNull(Llm.loadConfig(db))
        assertNull(Vision.loadConfig(db))
        assertThrows(IllegalStateException::class.java) { ModelPrefs.resolveChat(db, "cloud:" + id) }
        val request = okhttp3.Request.Builder().url("https://example.test/").build()
        assertThrows(java.io.IOException::class.java) { client.newCall(request).execute() }
        assertFalse(resolved)
        AppNetwork.setOffline(db, false)
        assertEquals("cloud:" + id, ModelPrefs.chatSel(db))
        assertEquals("model", Llm.loadConfig(db)?.model)
    }

    @Test fun exactRenderedBudgetKeepsQuestionAndOnlySentCitations() {
        val q = "保留问题末尾🧪"
        val candidates = listOf(Hit(1, "large", 1, "x".repeat(300), 1f), Hit(2, "small", 1, "证据", 1f))
        val render = { rows: List<Pair<String,String>> -> rows.joinToString("|") { it.first + "=" + it.second } }
        val packed = ContextBuilder.pack("system", listOf("user" to "history".repeat(100)), q, "",
            candidates, 150, render) { it.length * 2 }
        assertEquals(listOf(2L), packed.included.map { it.docId })
        assertTrue(packed.prompt.contains(q) && packed.prompt.contains("[1]《small》"))
        assertFalse(packed.prompt.contains("large"))
        assertThrows(IllegalArgumentException::class.java) {
            ContextBuilder.pack("", emptyList(), q.repeat(400), "", candidates, 150, render) { it.length }
        }
        val clipped = ContextBuilder.pack("s", emptyList(), q, "附件".repeat(1000), candidates, 100, render) { it.length }
        assertTrue(clipped.attachmentClipped && clipped.prompt.contains(q))
        assertTrue(clipped.prompt.length <= 100)
    }

    @Test fun cleanupSkipsLiveAndNewFilesAndAbortsOnMalformedReferences() {
        val old = file("orphan").apply { setLastModified(1000L) }
        val live = file("used").apply { setLastModified(1000L) }
        val fresh = file("pending")
        val c = chat()
        db.addMessage(c, "user", "keep", attachments = attachment(live))
        assertEquals(1, db.cleanupAttachments(preview = true).first)
        assertTrue(old.exists())
        assertEquals(1, db.cleanupAttachments().first)
        assertFalse(old.exists())
        assertTrue(live.exists() && fresh.exists())
        db.addMessage(c, "user", "unknown", attachments = "[")
        assertTrue(runCatching { db.cleanupAttachments(before = Long.MAX_VALUE) }.isFailure)
        assertTrue(live.exists() && fresh.exists())
    }

    @Test fun encryptedBackupRoundTripRestoresFilesBlobsBranchesAndNoCredentials() {
        val c = chat()
        val file = file("中文.jpg").apply { writeBytes(ByteArray(700000) { (it % 255).toByte() }) }
        val q = db.addMessage(c, "user", "PRIVATE_测试", attachments = attachment(file))
        val a = db.addMessage(c, "assistant", "A", q)
        val branch = db.branchChat(db.chatById(c)!!, a)
        db.addTurnMemory(c, a, "memory", floatArrayOf(0.5f))
        db.setChatLorebooks(c, listOf(db.createLorebook("book")))
        val model = db.addCloudModel("chat", "A", "https://example.test", "secret", "model", null)
        db.setSetting("llm_key", "secret")
        val kb = db.createKb("知识库")
        val doc = db.addDoc(kb, "note")
        val source = File(context.filesDir, "docs/a.txt").apply { parentFile!!.mkdirs(); writeText("中文") }
        db.setDocSource(doc, source.absolutePath)
        db.setDocStatus(doc, "ready")
        db.addChunks(kb,doc,listOf(Triple(1,"chunk",floatArrayOf(1f, 0.25f))))
        val secret = "备份口令123456".toCharArray()
        val out = java.io.ByteArrayOutputStream()
        DataBackup.export(context, db, secret, out)
        val bytes = out.toByteArray()
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("PRIVATE_"))
        db.deleteChat(c)
        db.deleteChat(branch)
        db.deleteKb(kb)
        db.log("copy", null, null)
        val p = DataBackup.preview(context,db,secret,bytes.inputStream())
        assertEquals(4L,p.messages)
        assertEquals(0,p.missing)
        assertNull(db.chatById(c))
        DataBackup.restore(context,db,p)
        assertEquals("PRIVATE_测试", db.questionForReply(c,a)?.content)
        assertEquals("memory",db.listTurnMemories(c).single().text)
        assertEquals(1,db.chatLoreIds(c).size)
        assertEquals(700000L,file.length())
        assertEquals("中文",source.readText())
        assertArrayEquals(floatArrayOf(1f,0.25f),db.chunksOfKb(kb).single().emb,0f)
        assertNull(db.getSetting("llm_key"))
        assertEquals("",db.cloudModelById(model)?.apiKey)
        assertTrue(db.listLogs().isEmpty() && AppNetwork.offline(db))
        db.deleteChat(c)
        assertTrue(file.exists())
        db.deleteChat(branch)
        assertFalse(file.exists())
    }

    @Test fun invalidBackupsCannotReplaceCurrentData() {
        val c = chat()
        val f = file("keep.txt")
        db.addMessage(c, "user", "preserve", attachments = attachment(f))
        val out = java.io.ByteArrayOutputStream()
        val pass = "12345678".toCharArray()
        DataBackup.export(context,db,pass,out)
        val original = out.toByteArray()
        val changed = original.copyOf().also { it[it.lastIndex - 20] = (it[it.lastIndex - 20].toInt() xor 1).toByte() }
        for ((bytes, password) in listOf(original to "bad-password".toCharArray(), changed to pass,
            original.copyOf(original.size - 20) to pass, (original + 1.toByte()) to pass)) {
            assertTrue(runCatching { DataBackup.preview(context, db, password, bytes.inputStream()) }.isFailure)
            assertEquals("preserve",db.messages(c).single().content)
            assertEquals("fixture",f.readText())
        }
    }

    @Test fun recoveryRevertsInterruptedSwapAndPreservesCommittedFiles() {
        val base = context.filesDir
        val old = File(base, ".restore-old").apply { mkdirs() }
        val token = File(old, "id")
        token.writeText("unfinished")
        File(old, "attachments/keep").apply { parentFile!!.mkdirs(); writeText("old") }
        val current = file("keep")
        DataBackup.recover(base,db.writableDatabase)
        assertEquals("old", current.readText())
        assertFalse(old.exists())
        old.mkdirs()
        token.writeText("completed")
        File(old,"attachments/keep").apply { parentFile!!.mkdirs(); writeText("obsolete") }
        db.setSetting("backup_restore_id","completed")
        current.writeText("restored")
        DataBackup.recover(base,db.writableDatabase)
        assertEquals("restored", current.readText())
        assertFalse(old.exists())
    }

    @Test fun restoreRequiresSeparateConsentForMissingSourceAndRejectsActiveImports() {
        val c = chat()
        val f = file("gone")
        db.addMessage(c, "user", "preserve", attachments = attachment(f))
        f.delete()
        val out = java.io.ByteArrayOutputStream()
        val pass = "12345678".toCharArray()
        DataBackup.export(context,db,pass,out)
        DataBackup.preview(context,db,pass,out.toByteArray().inputStream()).use { p ->
            assertEquals(1, p.missing)
            assertThrows(IllegalStateException::class.java) { DataBackup.restore(context,db,p) }
            val doc = db.addDoc(db.createKb("active"), "pending")
            db.setDocSource(doc,"/pending")
            assertThrows(IllegalStateException::class.java) { DataBackup.restore(context,db,p, true) }
            assertNotNull(db.docById(doc))
            db.setDocStatus(doc,"failed")
            DataBackup.restore(context,db,p,true)
            assertNull(db.docById(doc))
            assertEquals("preserve", db.messages(c).single().content)
        }
    }

    @Test fun real034BackupFromAndroidMigratesInStage() {
        val bytes=requireNotNull(javaClass.getResourceAsStream("/upgrade034.ophelia"))
        val p=bytes.use { DataBackup.preview(context,db,"SampleOnly123".toCharArray(),it) }
        assertEquals(1L,p.messages)
        DataBackup.restore(context,db,p)
        val old=db.listChats("chat").single()
        assertEquals("Upgrade_034_Keep",db.messages(old.id).single().content)
        assertTrue(AppNetwork.offline(db))
    }

    private fun document(kb:Long,name:String,text:String,page:Int=1):Long {
        val d=db.addDoc(kb,name,"text")
        val gen=db.importGeneration(d)!!
        db.commitImportPage(d,gen,page,page,text.length,listOf(Triple(page,text,floatArrayOf(1f))),text)
        db.importStatus(d,gen,"ready")
        return d
    }

    @Test fun emptyScopeRevisionsArchivedEditAndPrivateCloud() {
        val a=db.createKb("A")
        val b=db.createKb("B")
        val first=document(a,"A","A-17")
        val second=document(b,"B","B-17")
        val id=db.createChat("work","work",null,a)
        val row=db.chatById(id)!!
        val before=Library.resolve(db,row)
        assertEquals(listOf(first),before.docs)
        db.updateChatKbs(id,null)
        assertTrue(Library.resolve(db,row).docs.isEmpty())
        assertEquals("[]",db.chatById(id)!!.kbs)
        assertNull(db.chatById(id)!!.kbId)
        db.updateChatKbs(id,"[$a,$b]")
        db.setSetting("private_$b","1")
        db.setSetting("sel_chat","cloud:123")
        Library.change(db,id,"documents","[$first]")
        val src=Library.resolve(db,row)
        assertTrue(src.local)
        assertFalse(ModelPrefs.isCloud(ModelPrefs.forTask(db,src.local,false)))
        assertNotEquals(before.key,src.key)
        assertFalse(second in src.docs)
        val msg=db.addMessage(id,"assistant","answer",citations="[]",scopeKey=src.key)
        db.updateMessageContent(msg,"changed")
        assertNull(db.messages(id).single().citations)
    }

    @Test fun versionActivatesOnlyOnSuccessAndStaleLinksAreVisible() {
        val k=db.createKb("A")
        val old=document(k,"file","青岚 7天")
        val new=db.addDoc(k,"file")
        db.writableDatabase.execSQL("UPDATE library_doc SET replaces=? WHERE id=?",arrayOf(old,new))
        db.addChunks(k,new,listOf(Triple(1,"青岚 14天",floatArrayOf(1f))))
        val gen=db.importGeneration(new)!!
        db.importStatus(new,gen,"failed")
        assertEquals(old,Hybrid.search(db,k,"青岚",floatArrayOf()).single().docId)
        db.importStatus(new,gen,"ready")
        assertEquals(new,Hybrid.search(db,k,"青岚",floatArrayOf()).single().docId)
        val r=JSONObject().put("docId",old).put("version","1")
        assertTrue(Knowledge.stale(db,r).isNotEmpty())
        db.deleteDoc(old)
        assertEquals("来源已删除",Knowledge.stale(db,r))
    }

    @Test fun evidenceQuotationAndEndOfPassage() {
        val hit=Hit(1,"doc",1,"甲".repeat(320)+"青岚期限 14 天（定制品除外）",1f)
        val clipped=ContextBuilder.excerpt(hit,"青岚",100)
        assertTrue("除外" in clipped.text)
        assertEquals("",Knowledge.checkQuotes("“定制品除外”[1]",listOf(clipped)))
        assertTrue("不符" in Knowledge.checkQuotes("“定制品可退”[1]",listOf(clipped)))
        assertTrue("超出" in Knowledge.checkQuotes("错误[2]",listOf(clipped)))
    }

    @Test fun csvMultilineAndHeadingRepeat() {
        val file=File(context.cacheDir,"sample.csv")
        file.writeText("商品,金额（元）,备注\n青岚,13,\"首行\n第二行\"\n"+(3..120).joinToString("\n") { "物料$it,$it,普通" })
        val rows=Extract.extract(context,file,"csv")
        assertTrue(rows.size>2 && rows.all { "金额（元）" in it.second })
        assertTrue("首行\n第二行" in rows.first().second)
        assertTrue("行120" in rows.last().second)
    }

    @Test fun offlineDeleteClearsSavedSelection() {
        val id=db.addCloudModel("chat","test","https://example.test","sample","model",null)
        db.setSetting("sel_chat","cloud:$id")
        db.setSetting("llm_key","old")
        AppNetwork.setOffline(db,true)
        db.deleteCloudModel(id)
        AppNetwork.setOffline(db,false)
        assertFalse(ModelPrefs.isCloud(ModelPrefs.chatSel(db)))
        assertTrue(db.getSetting("llm_key").isNullOrEmpty())
    }

    @Test fun semanticOnlyHitSurvivesBlobLengthFilter() {
        val kb = db.createKb("dense-only")
        // This pair now also has a lexical alias. Isolate the vector path, including
        // the zero-hit and wrong-dimension controls, with the library switch.
        Synonyms.save(db,kb,Synonyms.Vocabulary(enabled=false))
        val doc = db.addDoc(kb, "sample.txt", "text")
        val gen = db.importGeneration(doc)!!
        val vector = FloatArray(512).apply { this[0] = 1f }
        val body = "气象预告"
        assertTrue(db.commitImportPage(doc, gen, 1, 1, body.length,
            listOf(Triple(1, body, vector)), body))
        db.writableDatabase.execSQL("UPDATE library_doc SET profile=? WHERE id=?",
            arrayOf(Library.PROFILE, doc))
        db.importStatus(doc, gen, "ready")
        val query = "天气预报"
        assertTrue(Hybrid.search(db, kb, query, floatArrayOf()).isEmpty())
        assertTrue(Hybrid.search(db, kb, query, floatArrayOf(1f)).isEmpty())
        val hits = Hybrid.search(db, kb, query, vector)
        assertEquals(1, hits.size)
        assertEquals(doc, hits.single().docId)
        assertEquals(1f, hits.single().dense, 0.0001f)
        assertTrue(Knowledge.useful(hits.single()))
    }

    /** Synthetic corpus. No inference or OCR engine is invoked here. */
    @Test fun sixtyAnnotatedRetrievalCases() {
        val a=db.createKb("current")
        val b=db.createKb("earlier")
        val hidden=db.createKb("unselected")
        val known=mutableMapOf<String,Long>()
        val rows=requireNotNull(javaClass.getResourceAsStream("/questions.tsv")).bufferedReader().readLines().drop(1)
        assertEquals(60,rows.size)
        rows.forEach { line ->
            val p=line.split('\t')
            val name=p[1]
            val page=p[2].toInt()
            if(name !in known && p[5]!="none") {
                known[name]=document(a,name,p[5],page)
            }
            if(p[6]!="none") known["old-$name"]=document(b,"old-$name",p[6],page)
            document(hidden,"unselected",p[3]+" OUTSIDE_SCOPE")
        }
        val id=db.createChat("work","evaluation",null,a)
        for(line in rows) {
            val p=line.split('\t')
            val compare=p[0]=="compare"
            db.updateChatKbs(id,if(compare) "[$a,$b]" else "[$a]")
            val source=Library.resolve(db,db.chatById(id)!!)
            val history=if(p[4]=="none") emptyList() else listOf(MessageRow(1,id,"user",p[4],1))
            val f=Knowledge.search(context,db,source,p[3],history,"") {floatArrayOf()}
            assertTrue(line,f.hits.none { it.kbId==hidden })
            if(p[5]=="none") {
                assertTrue(line,f.reason.isNotBlank())
                continue
            }
            val needed=if(compare) listOf(p[5],p[6]) else listOf(p[5])
            val sent=ContextBuilder.hits(f.usable,300,1600,5,f.query)
            assertEquals(line,"",f.reason)
            for(quote in needed) {
                assertTrue(line,f.hits.take(5).any { quote in it.text && it.page==p[2].toInt() })
                assertTrue(line,sent.any { quote in it.text })
            }
        }
    }


    @Test fun columnMathFiltersAndRejectsNonNumericalCells() {
        val kb=db.createKb("rows")
        val d=db.addDoc(kb,"data.csv","csv")
        val gen=db.importGeneration(d)!!
        val body="【表格】sku,价格（元）,备注\n行2\tA-12,10,\"样本\n第二行\"\n行3\tA-17,20.75,普通"
        db.commitImportPage(d,gen,1,1,body.length,emptyList(),body)
        assertTrue("合计 30.75" in ColumnStats.compute(db,db.docById(d)!!,"2","",""))
        assertTrue("合计 10" in ColumnStats.compute(db,db.docById(d)!!,"2","A-12",""))
        assertThrows(IllegalArgumentException::class.java) {ColumnStats.compute(db,db.docById(d)!!,"1","","")}
    }

    @Test fun versionedLightBackupPreservesOriginalNotesAndRebuildsSearch() {
        val kb=db.createKb("sample")
        val d=document(kb,"manual","青岚 A-17 退货期限为14天（定制品除外）")
        val id=db.createChat("work","test",null,kb)
        val row=db.chatById(id)!!
        val src=Library.resolve(db,row)
        Library.record(db,src)
        val f=Knowledge.search(context,db,src,"A17",emptyList(),"") {floatArrayOf()}
        assertTrue(f.usable.isNotEmpty())
        val q=db.addMessage(id,"user","A17",scopeKey=src.key)
        val refs=Knowledge.refs(f,f.hits,"期限为14天[1]")
        db.addMessage(id,"assistant","期限为14天[1]",q,citations=refs,scopeKey=src.key)
        Projects.save(db,row,db.messages(id).last(),Knowledge.references(refs))
        db.setSetting("allowed_cloud_32","https://example.test")
        val out=java.io.ByteArrayOutputStream()
        val password="demoTest123".toCharArray()
        DataBackup.export(context,db,password,out,false)
        db.deleteKb(kb)
        DataBackup.restore(context,db,DataBackup.preview(context,db,password,out.toByteArray().inputStream()))
        assertTrue("ophelia://source/$d/1" in Projects.markdown(db,kb))
        assertEquals(0,db.chunksOfKb(kb).single().emb.size)
        assertNull(db.getSetting("allowed_cloud_32"))
        assertEquals(d,Hybrid.search(db,kb,"青岚",floatArrayOf()).single().docId)
        assertTrue(db.documentText(d,1).contains("定制品除外"))
        db.updateChatKbs(id,null)
        assertEquals(id,Library.affected(db,kb).single().id)
    }

    @Test fun savedModelPartInstallsWithoutRequest() {
        AppNetwork.setOffline(db,true)
        val folder=LocalModels.dir(context)
        val part=File(folder,"test.bin.part").apply { writeText("test data") }
        val spec=LocalModels.Spec("t","sample","test.bin","9","sample","https://example.test",part.length(),Catalog.sha256(part))
        try {
            val success=LocalModels.download(context,spec,null) {_,_->}.getOrThrow()
            assertTrue(success.isFile)
            assertEquals("test data",success.readText())
            assertFalse(part.exists())
        } finally {AppNetwork.setOffline(db,false)}
    }

    @Test fun simulatedStreamShowsOnlySelectedMaterials() {
        AppNetwork.setOffline(db,false)
        val a=db.createKb("allowed")
        val b=db.createKb("excluded")
        document(a,"public","A-17 可退 14 天（定制除外）")
        document(b,"other","A-17 PRIVATE_MARKER")
        val row=db.chatById(db.createChat("work","test",null,a))!!
        val f=Knowledge.search(context,db,Library.resolve(db,row),"A-17",emptyList(),"") {floatArrayOf()}
        val input=ContextBuilder.question("A-17",f.usable)
        AppNetwork.setOffline(db,true)
        val old=db.addMessage(row.id,"user","OFFLINE_HISTORY",attachments="""[{"type":"file","text":"OFFLINE_FILE"}]""",
            scopeKey=Library.resolve(db,row).key)
        AppNetwork.setOffline(db,false)
        val next=db.addMessage(row.id,"user","A-17",old,scopeKey=Library.resolve(db,row).key)
        val history=ContextPolicy.pack(ContextPolicy.history(db,row,next,Library.resolve(db,row),true),2100)
        val received=java.util.concurrent.CompletableFuture<String>()
        java.net.ServerSocket(0,1,java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val thread=kotlin.concurrent.thread(isDaemon=true) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout=5000
                        val stream=java.io.DataInputStream(socket.getInputStream())
                        var size=0
                        while(true) {
                            val header=buildString {
                                while(true) {
                                    val ch=stream.readUnsignedByte().toChar()
                                    if(ch=='\n') break
                                    if(ch!='\r') append(ch)
                                }
                            }
                            if(header.isEmpty()) break
                            if(header.startsWith("Content-Length:",true)) size=header.substringAfter(':').trim().toInt()
                        }
                        val body=ByteArray(size)
                        stream.readFully(body)
                        received.complete(String(body))
                        val reply="data: {\"choices\":[{\"delta\":{\"content\":\"14 天（定制除外）[1]\"}}]}\n\ndata: [DONE]\n\n"
                        val headers="HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${reply.toByteArray().size}\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().write((headers+reply).toByteArray())
                    }
                }catch(e:Exception) {received.completeExceptionally(e)}
            }
            val config=Llm.Config("http://127.0.0.1:${server.localPort}/v1","sample","fake")
            val pieces=StringBuilder()
            val reply=Llm.chatStream(config,Knowledge.instruction("严格资料",false),history,input,{pieces.append(it)}).getOrThrow()
            thread.join(5000)
            assertEquals("14 天（定制除外）[1]",reply)
            assertEquals(reply,pieces.toString())
            assertFalse("PRIVATE_MARKER" in received.get())
            assertFalse("OFFLINE_" in received.get())
            assertTrue("可退 14 天" in received.get())
            assertTrue(Knowledge.references(Knowledge.refs(f,f.usable,reply)).single().getBoolean("used"))
        }
    }

}
