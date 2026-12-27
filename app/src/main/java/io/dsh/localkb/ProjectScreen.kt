package io.dsh.localkb

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File

@Composable
fun ProjectScreen(db:Db,kb:Kb,start:(String)->Unit,back:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var docs by remember { mutableStateOf(emptyList<DocItem>()) }
    var editions by remember { mutableStateOf(emptyMap<Long,Edition>()) }
    var reader by remember { mutableStateOf<Pair<Long,Int>?>(null) }
    var calc by remember { mutableStateOf<DocItem?>(null) }
    var kind by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<DocItem?>(null) }
    var removing by remember { mutableStateOf<DocItem?>(null) }
    var recover by remember { mutableStateOf<DocItem?>(null) }
    var recursive by remember { mutableStateOf(false) }
    var privateKb by remember { mutableStateOf(db.getSetting("private_${kb.id}")=="1") }
    var batch by remember { mutableStateOf<Batch?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var showAcceleration by remember(kb.id) { mutableStateOf(false) }
    var vocabulary by remember(kb.id) { mutableStateOf<Synonyms.Vocabulary?>(null) }
    var vocabularyOpen by remember(kb.id) { mutableStateOf(false) }
    if(vocabularyOpen) vocabulary?.let { initial ->
        SynonymEditor(db,kb,initial) { saved ->
            vocabularyOpen=false
            if(saved!=null) {
                vocabulary=saved
                status="同义词已更新，下次搜索生效"
            }
        }
    }
    var review by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf(emptyList<Triple<Long,String,String>>()) }
    var archived by remember { mutableStateOf(false) }
    fun task(label:String,block:()->String) {
        if(busy) return
        busy=true
        status=label
        scope.launch {
            try { status=withContext(Dispatchers.IO) {block()} }
            catch(e:Exception) {status=e.message ?: "操作失败，请检查文件和授权"}
            finally { busy=false;refresh++ }
        }
    }
    if(showAcceleration) AccelerationDialog(db,kb,close={showAcceleration=false}) { enable ->
        showAcceleration=false
        task(if(enable) "正在补建检索加速数据…" else "正在清理检索加速数据…") {
            ImportQueue.setAcceleration(context,db,kb.id,enable)
            if(enable) {
                val info=VectorBlocks.status(db,kb.id)
                when {
                    info.ready==info.total -> "检索加速已开启"
                    !info.enoughSpace -> "已开启，可用空间较少，暂时使用原始向量检索"
                    else -> "已安排后台补建，完成前仍可正常搜索"
                }
            } else "已关闭加速，清出的空间可供数据库复用"
        }
    }
    LaunchedEffect(kb.id,refresh) {
        vocabulary=withContext(Dispatchers.IO) { Synonyms.load(db,kb.id) }
        do {
            val rows=withContext(Dispatchers.IO) {db.listDocs(kb.id) to Library.editions(db,kb.id)}
            docs=rows.first
            editions=rows.second
            notes=withContext(Dispatchers.IO) {Projects.notes(db,kb.id)}
            if(editions.values.none { it.rebuilding } && docs.none { it.status in listOf("queued","parsing","embedding","copying","paused") }) break
            kotlinx.coroutines.delay(1200)
        } while(true)
    }
    val filtered=remember(docs,editions,query,kind,archived,vocabulary) {
        val plan=vocabulary?.let { Synonyms.plan(it,query) }
        docs.filter { d ->
            val e=editions[d.id]
            (kind.isBlank() || d.kind==kind) && (archived || e?.archived!=true) &&
                (query.isBlank() || listOfNotNull(d.name,e?.version,e?.tags,e?.date).any {
                    it.contains(query,true) || plan!=null && plan.match(Hybrid.norm(it))!=null
                })
        }
    }
    val files=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if(uris.isNotEmpty()) task("核对文件与重复项…") {
            batch=Projects.preview(context,db,kb.id,uris,null,false)
            ""
        }
    }
    val folder=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if(uri!=null) task("扫描目录…") {
            batch=Projects.preview(context,db,kb.id,emptyList(),uri,recursive)
            ""
        }
    }
    val relink=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val doc=recover
        if(uri!=null && doc!=null) task("恢复原件…") {
            ImportQueue.enqueue(context,db,kb.id,uri,queryName(context,uri),recover=doc.id)
            if(doc.status=="ready") "已核验并补回原件，引用保持不变" else "已重新登记"
        }
    }
    var exportDialog by remember { mutableStateOf(false) }
    var exportAllowed by remember { mutableStateOf(emptySet<Long>()) }
    var exportBody by remember { mutableStateOf("") }
    val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        val approved=exportBody
        exportBody=""
        if(uri!=null && approved.isNotBlank()) task("导出中…") {
            requireNotNull(context.contentResolver.openOutputStream(uri,"wt")).bufferedWriter().use { it.write(approved) }
            "Markdown 已保存"
        }
    }
    if(exportDialog) {
        val refs=remember(notes) { notes.flatMap { Projects.evidence(it.third) } }
        val groups=refs.groupBy { it.optLong("kbId") }
        val eligible=notes.count { item ->
            val r=Projects.evidence(item.third)
            r.isNotEmpty() && r.none { it.optBoolean("needsReview") } && (!privateKb || kb.id in exportAllowed) &&
                r.all { it.optLong("kbId")==kb.id || it.optLong("kbId") in exportAllowed }
        }
        AlertDialog(onDismissRequest={exportDialog=false},title={Text("确认导出范围")},
            text={Column(Modifier.heightIn(max=380.dp).verticalScroll(rememberScrollState())) {
                Text("将明文保存 $eligible / ${notes.size} 条问答和实引或手选原文。未授权、缺引用和删除引文待复核的笔记整条跳过。")
                groups.forEach { (id,items) ->
                    val label=items.first().optString("kb")+" · ${items.size} 条原文"
                    if(id!=kb.id || privateKb) ToggleLine("允许导出 "+label,id in exportAllowed) {
                        exportAllowed=if(it) exportAllowed+id else exportAllowed-id
                    } else Text(label)
                }
                refs.take(5).forEach { Text("· "+it.optString("quote").take(65),fontSize=12.sp) }
            }},
            confirmButton={TextButton(enabled=eligible>0,onClick={
                exportBody=Projects.markdown(db,kb.id,exportAllowed)
                exportDialog=false
                if(exportBody.isNotBlank()) export.launch(kb.name+".md")
            }){Text("选择保存位置")}},
            dismissButton={TextButton(onClick={exportDialog=false}){Text("取消")}})
    }
    androidx.activity.compose.BackHandler { if(!busy) back() }
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal=14.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            TextButton(enabled=!busy,onClick=back) {Text("返回")}
            Text(kb.name,Modifier.weight(1f),fontSize=20.sp,maxLines=1,color=AppColors.text)
            Text("仅限本机",fontSize=12.sp,color=AppColors.muted)
            Switch(privateKb,{privateKb=it;db.setSetting("private_${kb.id}",if(it) "1" else "0")})
        }
        Actions { if(!busy) start(it) }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            listOf("文档管理","项目笔记","关联与冲突").forEachIndexed { i,label ->
                TextButton(onClick={tab=i}) {Text((if(i==tab) "✓ " else "")+label)}
            }
        }
        if(status.isNotEmpty()) Text(status,Modifier.padding(4.dp),color=AppColors.accent,fontSize=13.sp,maxLines=3)
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp),contentPadding=PaddingValues(bottom=36.dp)) {
            if(tab==0) {
                item {
                    Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                        Button(enabled=!busy,onClick={files.launch(arrayOf("*/*"))}) {Text("导入文件")}
                        TextButton(enabled=!busy,onClick={folder.launch(null)}) {Text("导入目录")}
                        Checkbox(recursive,{recursive=it});Text("含子目录",fontSize=12.sp,color=AppColors.text)
                    }
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        OutlinedTextField(query,{query=it},Modifier.weight(1f),label={Text("筛选文档",maxLines=1)},
                            placeholder={Text("名称、版本、标签、日期",maxLines=1)},
                            singleLine=true)
                        TextButton(enabled=!busy && vocabulary!=null,onClick={vocabularyOpen=true}){Text("同义词")}
                        TextButton(enabled=!busy,onClick={showAcceleration=true}){Text("检索加速")}
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        (listOf("")+docs.map { it.kind }.distinct()).forEach { format ->
                            TextButton(onClick={kind=format}) {Text((if(kind==format) "✓ " else "")+format.ifBlank { "全部类型" })}
                        }
                    }
                    val outdated=docs.filter { d ->
                        d.status=="ready" && editions[d.id]?.let { it.profile!=Library.PROFILE && !it.rebuilding }==true &&
                            d.srcPath?.let { File(it).isFile }==true
                    }
                    if(outdated.isNotEmpty()) TextButton(enabled=!busy,onClick={
                        task("提交重建任务…") {
                            val done=outdated.count { runCatching { ImportQueue.retry(context,db,it) }.isSuccess }
                            "已安排 $done / ${outdated.size} 份重建，完成前仍可查原文"
                        }
                    }) { Text("补建语义索引（${outdated.size}）") }
                    ToggleLine("显示历史版本",archived) {archived=it}
                    if(docs.isEmpty()) Text("导入后可以直接搜原文。支持 PDF、图片、Office 文档、电子书和纯文本。",color=AppColors.muted)
                }
                items(filtered,key={it.id}) { d ->
                    val e=editions[d.id]
                    val missing=d.srcPath?.let { File(it).isFile }!=true
                    val failed=d.status in listOf("empty","failed","paused")
                    val state=when(d.status) {
                        "ready" -> if(e?.archived==true) "历史版本" else "就绪"
                        "embedding" -> "索引中"
                        "copying" -> "复制中"
                        "queued" -> "等待导入"
                        "parsing" -> "解析中"
                        "empty" -> "无文字"
                        "paused" -> "已暂停"
                        else -> "未完成"
                    }
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text(d.name+" · v"+e?.version,fontSize=16.sp)
                            Text("$state · ${d.pagesDone}/${d.pages} · ${d.chars} 字  ${e?.date.orEmpty()} ${e?.tags.orEmpty()}",fontSize=12.sp)
                            if(d.status=="ready") Text(listOfNotNull(
                                if(e?.rebuilding==true) "重建中，原索引可用" else if(e?.profile==Library.PROFILE) "语义索引就绪" else "仅关键词 · 建议重建",
                                if(missing) "缺原件 · 可搜摘录" else null
                            ).joinToString(" · "),fontSize=12.sp,color=if(missing) AppColors.warn else AppColors.muted)
                            if(!e?.problem.isNullOrBlank()) Text(e?.problem.orEmpty(),color=AppColors.warn)
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                if(d.pagesDone>0) TextButton(onClick={reader=d.id to 1}) {Text("原文")}
                                if(d.status=="ready" && d.kind in listOf("csv","xlsx"))
                                    TextButton(onClick={calc=d}) {Text("列计算")}
                                TextButton(onClick={editing=d}) {Text("版本与复核")}
                                if(d.status=="ready" || failed) TextButton(enabled=!busy && e?.rebuilding!=true,onClick={
                                    if(missing) {
                                        recover=d;relink.launch(arrayOf("*/*"))
                                    } else task("登记中…") {ImportQueue.retry(context,db,d);"已排队，完成后自动切换"}
                                }) {Text(if(missing) "补回原件" else if(failed) "重试" else "重建索引")}
                                TextButton(enabled=!busy,onClick={removing=d}) {Text("删除",color=AppColors.danger)}
                            }
                        }
                    }
                }
            } else if(tab==1) {
                item {
                    TextButton(enabled=notes.isNotEmpty(),onClick={exportAllowed=emptySet();exportDialog=true}) { Text("导出 Markdown") }
                    if(notes.isEmpty()) Text("打开问答的来源列表，点击「收藏问答和引文」。",color=AppColors.muted)
                }
                items(notes) { (id,body,json) ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text(body)
                            val citations=remember(json) { Projects.evidence(json) }
                            if(citations.isEmpty() || citations.any { it.optBoolean("needsReview") })
                                Text("引文缺失或已移除，仅保留本机正文，不参与导出",color=AppColors.warn)
                            citations.forEach { r ->
                                val stale=Knowledge.stale(db,r)
                                TextButton(enabled=stale!="来源已删除",onClick={reader=r.optLong("docId") to r.optInt("page")}) {
                                    Text(Projects.sourceLabel(r)+" "+stale)
                                }
                            }
                            TextButton(onClick={db.writableDatabase.delete("project_note","id=?",arrayOf(id.toString()));refresh++}) {Text("移除收藏")}
                        }
                    }
                }
            } else item {
                Text("按年龄、日期、规则和数值寻找关联与差异，包含历史版本。以下为规则提示，请回原文确认。",color=AppColors.muted)
                Button(enabled=!busy,onClick={task("本机分析中…"){ review=Projects.review(db,kb.id);"" }}) { Text("检查并建议标签") }
                Text(review,color=AppColors.text)
            }
        }
    }
    batch?.let { b ->
        var newer by remember { mutableStateOf(false) }
        val selection=b.items.filter { it.same==0L || newer }
        AlertDialog(onDismissRequest={batch=null},title={Text("导入预览")},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("将导入 ${selection.size} 份 · 已有 ${b.items.count { it.same!=0L }} · 跳过 ${b.skipped} · 失败 ${b.errors.size}")
                Text(b.items.groupingBy { Extract.kindOf(it.name) }.eachCount().entries.joinToString { "${it.key} ${it.value}" })
                if(b.items.isEmpty() && b.errors.isEmpty()) Text("未发现支持的文件")
                b.errors.take(10).forEach { Text(it) }
                if(b.items.any { it.same!=0L || it.older!=0L }) ToggleLine("同名或重复文件作为新版，成功后归档原版",newer) {newer=it}
                selection.take(50).forEach { Text(it.name) }
            }
        },confirmButton={ TextButton(enabled=selection.isNotEmpty(),onClick={
            batch=null
            task("正在复制…") {
                var added=0
                val errors=mutableListOf<String>()
                selection.forEachIndexed { i,item ->
                    status="复制 ${i+1}/${selection.size} · "+item.name
                    runCatching {
                        val prior=if(!newer) 0L else item.older.takeIf { it!=0L } ?: item.same
                        if(ImportQueue.enqueue(context,db,kb.id,item.uri,item.name,prior,expected=item.digest)>0) added++
                    }.onFailure {errors.add(item.name+" "+it.message)}
                }
                "已加入 $added 份，失败 ${errors.size} "+errors.firstOrNull().orEmpty()
            }
        }) {Text("开始导入")} },dismissButton={TextButton(onClick={batch=null}){Text("取消")}})
    }
    calc?.let { d ->
        var sheet by remember { mutableStateOf("") }
        var col by remember { mutableStateOf("") }
        var filter by remember { mutableStateOf("") }
        var result by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest={calc=null},title={Text("本机列计算")},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("首行用作列名，统计其余已导入记录。请先检查表内是否含小计或隐藏行。")
                if(d.kind=="xlsx") OutlinedTextField(sheet,{sheet=it},label={Text("工作表名称")})
                OutlinedTextField(col,{col=it},label={Text(if(d.kind=="xlsx") "列字母" else "第几列（从 1 开始）")})
                OutlinedTextField(filter,{filter=it},label={Text("整行包含（可留空）")})
                Text(result)
            }
        },confirmButton={TextButton(onClick={
            scope.launch {
                result=withContext(Dispatchers.IO) {
                    runCatching { ColumnStats.compute(db,d,col,filter,sheet) }.getOrElse {it.message ?: "无法确认数据"}
                }
            }
        }) { Text("计算") }},dismissButton={TextButton(onClick={calc=null}) {Text("关闭")}})
    }
    editing?.let { d ->
        val e=editions[d.id] ?: return@let
        var version by remember { mutableStateOf(e.version) }
        var date by remember { mutableStateOf(e.date) }
        var tags by remember { mutableStateOf(e.tags) }
        var archive by remember { mutableStateOf(e.archived) }
        var number by remember { mutableStateOf("1") }
        val page=number.toIntOrNull() ?: 0
        val checks by produceState(emptyList<String>(),d.id) {
            value=withContext(Dispatchers.IO) {db.readableDatabase.rawQuery("SELECT page,method,length(body) FROM source_unit WHERE doc_id=? ORDER BY page",arrayOf(d.id.toString())).use {
                buildList {while(it.moveToNext()) add("${it.getInt(0)} · ${it.getString(1)} · ${it.getInt(2)} 字")}
            }}
        }
        AlertDialog(onDismissRequest={editing=null},title={Text(d.name)},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(version,{version=it},label={Text("版本")})
                OutlinedTextField(date,{date=it},label={Text("生效日期（留空为未知）")})
                OutlinedTextField(tags,{tags=it},label={Text("标签")})
                ToggleLine("归档，默认不检索",archive) {archive=it}
                OutlinedTextField(number,{number=it},label={Text("指定页或节")})
                Row {
                    TextButton(enabled=page in 1..d.pagesDone,onClick={reader=d.id to page}) {Text("检查原文")}
                    if(d.kind=="pdf") TextButton(enabled=page in 1..d.pagesDone && d.status=="ready" && editions[d.id]?.rebuilding!=true,onClick={
                        editing=null
                        task("重新识别…") {ImportQueue.retry(context,db,d,page);"已安排 OCR，重建完成前仍使用原索引"}
                    }) {Text("重跑此页 OCR")}
                }
                Text(checks.joinToString("\n"),fontSize=12.sp)
            }
        },confirmButton={TextButton(onClick={
            db.writableDatabase.execSQL("UPDATE library_doc SET version=?,active_date=?,tags=?,archived=? WHERE id=?",
                arrayOf(version.ifBlank {"1"},date,tags,if(archive) 1 else 0,d.id))
            editing=null;refresh++
        }) {Text("保存")}})
    }
    removing?.let { d ->
        var purge by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest={removing=null},title={Text("删除 "+d.name+"？")},text={
            Column {
                Text("本库有 ${Library.affected(db,kb.id).size} 个关联任务。默认保留历史，原文将标为已删除。")
                ToggleLine("同时删除本库所有关联任务和笔记",purge) {purge=it}
            }
        },confirmButton={TextButton(onClick={
            removing=null
            task("删除中…") { if(purge) Projects.purge(db,kb.id);ImportQueue.deleteDoc(context,db,d);"已删除" }
        }) {Text("确认删除")}},dismissButton={TextButton(onClick={removing=null}){Text("取消")}})
    }
    reader?.let { (id,page) -> SourceReader(db,id,page) {reader=null} }
}

@Composable
private fun SynonymEditor(db:Db,kb:Kb,vocabulary:Synonyms.Vocabulary,close:(Synonyms.Vocabulary?)->Unit) {
    var builtIn by remember { mutableStateOf(vocabulary.enabled) }
    var groups by remember { mutableStateOf(vocabulary.custom) }
    var problem by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    AlertDialog(onDismissRequest={if(!saving) close(null)},title={Text("同义词 · "+kb.name,maxLines=2)},
        text={ Column(Modifier.verticalScroll(rememberScrollState())) {
            ToggleLine("使用内置同义词",builtIn){ if(!saving) builtIn=it }
            Text("例如搜索「西红柿」也能找到「番茄」。引号内的原词和带数字的编号不做同义词扩展。",fontSize=13.sp)
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(value=groups,onValueChange={ groups=it; problem="" },
                label={Text("本库自定义词组")},enabled=!saving,
                placeholder={Text("星舟计划=星舟项目\n研发部=技术研发中心")},
                minLines=3,maxLines=7,modifier=Modifier.fillMaxWidth())
            Text("每行一组，用等号连接 2 至 6 个词。自定义词组优先，仅在这个库内生效，无需重建索引。",fontSize=12.sp)
            if(problem.isNotEmpty()) Text(problem,color=AppColors.danger,fontSize=13.sp)
        } },
        confirmButton={TextButton(enabled=!saving,onClick={
            saving=true
            scope.launch {
                try {
                    val value=Synonyms.Vocabulary(builtIn,groups.trim())
                    withContext(Dispatchers.IO) { Synonyms.save(db,kb.id,value) }
                    close(value)
                } catch(e:Exception) { problem=e.message ?: "无法保存，请重试" }
                finally { saving=false }
            }
        }){Text("保存")}},
        dismissButton={TextButton(enabled=!saving,onClick={close(null)}){Text("取消")}})
}

@Composable
private fun AccelerationDialog(db:Db,kb:Kb,close:()->Unit,apply:(Boolean)->Unit) {
    val context=LocalContext.current
    var status by remember(kb.id) { mutableStateOf<VectorBlocks.Status?>(null) }
    var failed by remember(kb.id) { mutableStateOf(false) }
    LaunchedEffect(kb.id) {
        runCatching { withContext(Dispatchers.IO) { VectorBlocks.status(db,kb.id) } }
            .onSuccess { status=it }.onFailure { failed=true }
    }
    AlertDialog(onDismissRequest=close,title={Text("检索加速 · "+kb.name,maxLines=2)},
        text={ Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            val info=status
            if(info==null) Text(if(failed) "读取失败，请稍后重试" else "正在统计…")
            else {
                val used=android.text.format.Formatter.formatFileSize(context,info.bytes)
                Text((if(info.enabled) "已开启" else "已关闭")+" · 加速数据 $used",color=AppColors.accent)
                Text(if(info.total==0) "本库暂无带向量的文档。" else "已完成 ${info.ready} / ${info.total} 份语义文档。")
                Text("加速数据仅保存在本机，不随备份导出。检索会用原始向量核对候选结果。",fontSize=14.sp)
                Text("关闭时会清理本库加速数据，保留原文和语义搜索。空间留给数据库复用，系统显示的文件大小可能不变。",fontSize=14.sp)
                if(!info.enoughSpace) Text("可用空间较少，已暂停创建新的加速数据。",color=AppColors.warn)
                else if(info.enabled && info.ready<info.total)
                    TextButton(onClick={apply(true)}) { Text("继续补建") }
            }
        } },
        confirmButton={status?.let { info ->
            TextButton(onClick={apply(!info.enabled)}) { Text(if(info.enabled) "关闭并清理" else "开启加速") }
        }},
        dismissButton={TextButton(onClick=close) { Text("返回") }})
}
