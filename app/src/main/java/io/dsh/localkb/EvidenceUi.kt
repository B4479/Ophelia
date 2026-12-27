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

@Composable
fun ToggleLine(label:String,checked:Boolean,onToggle:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().clickable { onToggle(!checked) }.padding(vertical=6.dp),
        verticalAlignment=Alignment.CenterVertically) {
        Checkbox(checked,null)
        Text(label,Modifier.padding(start=10.dp),fontSize=14.sp)
    }
}

@Composable
fun Actions(start:(String)->Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        listOf("搜原文","问资料","多文档对比").forEach {
            if(it=="问资料") Button(onClick={start(it)}) { Text(it) }
            else OutlinedButton(onClick={start(it)}) { Text(it) }
        }
    }
}

private suspend fun workPending(db:Db,row:ChatRow)=withContext(Dispatchers.IO) {
    row.mode=="work" && db.pendingDocs().any { it.kbId in Library.ids(row.kbs) }
}

@Composable
fun ScopeBar(db:Db,row:ChatRow,revision:Int,busy:Boolean,pick:()->Unit,changed:()->Unit) {
    var options by remember(row.id) { mutableStateOf(false) }
    val context=LocalContext.current
    var src by remember(row,revision) { mutableStateOf(Library.resolve(db,row)) }
    LaunchedEffect(row.id,revision,busy) {
        while(workPending(db,row)) {
            kotlinx.coroutines.delay(1800)
            src=withContext(Dispatchers.IO) { Library.resolve(db,row) }
        }
    }
    val names=remember(row,revision) { db.listKbs().filter { it.id in src.libraries }.joinToString("、") { it.name } }
    fun target(vision:Boolean):String {
        val sel=ModelPrefs.forTask(db,src.local,vision)
        val cloud=ModelPrefs.cloudModel(db,sel)
        return if(cloud!=null) "云端 "+cloud.name+if(cloud.apiKey.isBlank()) " 待配置" else ""
        else if(ModelPrefs.localModel(sel)?.let { Catalog.isInstalled(context,it) }==true) "本机" else "本机待安装"
    }
    val work=row.mode==MODE_WORK
    val label=if(work) src.mode+(if(src.compare) " · 对比" else "")+" · "+names.ifEmpty { "未选库" }+" (${src.docs.size} 份)" else ""
    val chat=target(false)
    val direction="生成 "+(if(work && src.mode=="搜原文") "关闭" else chat)+" · 识图 "+(if(work && src.mode=="搜原文") "本机 OCR" else target(true))+" · 摘要 "+if(work) "关闭" else chat
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable(enabled=work && !busy) { options=true }) {
            if(work) Text(label,color=AppColors.accent,fontSize=13.sp,maxLines=1)
            Text(direction,color=AppColors.muted,fontSize=11.sp,maxLines=2)
        }
        if(work) TextButton(enabled=!busy,onClick={options=true}) { Text("范围") }
    }
    if(options) {
        val docMap=remember(src) { src.libraries.associateWith { Library.editions(db,it) } }
        val all=remember(src) { src.libraries.flatMap { db.listDocs(it) }.filter { it.status=="ready" } }
        fun set(key:String,value:String) { Library.change(db,row.id,key,value);changed() }
        AlertDialog(onDismissRequest={options=false},title={ Text("回答方式与范围") },text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("切换资料后保留聊天记录，默认从新范围开始。",fontSize=12.sp)
                for(mode in listOf("搜原文","严格资料","资料优先","自由回答")) {
                    ToggleLine(mode+when(mode) {
                        "严格资料" -> " · 证据不足时停止"
                        "资料优先" -> " · 分列模型补充"
                        "自由回答" -> " · 不查库"
                        else -> " · 无需生成模型"
                    },src.mode==mode) { if(it) set("mode",mode) }
                }
                ToggleLine("比较多份资料",src.compare) { set("compare",if(it) "1" else "0") }
                ToggleLine("仅限本机（库级限制始终有效）",src.local) { set("local_task",if(it) "1" else "0") }
                ToggleLine("本机生成时沿用旧问题（私有范围禁用）",db.getSetting("carry_${row.id}")=="1") {set("carry",if(it) "1" else "0")}
                var read by remember { mutableStateOf(db.getSetting("read_refs")=="1") }
                ToggleLine("朗读来源编号",read) {read=it;db.setSetting("read_refs",if(it) "1" else "0")}
                TextButton(onClick={options=false;pick()}) { Text("更换知识库") }
                TextButton(onClick={ set("documents","*");set("pins","[]");set("exclude","[]") }) { Text("恢复当前版本全部资料，清除固定和排除") }
                for(doc in all) {
                    val e=docMap[doc.kbId]?.get(doc.id)
                    ToggleLine(doc.name+" · v"+e?.version+if(e?.archived==true) "（历史）" else "",doc.id in src.docs) {
                        val next=if(it) src.docs+doc.id else src.docs-doc.id
                        set("documents",JSONArray(next).toString())
                    }
                }
            }
        },confirmButton={TextButton(onClick={options=false}) {Text("完成")}})
    }
}

@Composable
fun SourceReader(db:Db,id:Long,initial:Int,quote:String="",offset:Int=0,onClose:()->Unit) {
    var page by remember(id,initial) { mutableIntStateOf(initial.coerceAtLeast(1)) }
    val doc=remember(id) { db.docById(id) }
    var pdf by remember { mutableStateOf(false) }
    Dialog(onDismissRequest={if(pdf) pdf=false else onClose()},properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxSize(),color=AppColors.bg,contentColor=AppColors.text) {
            if(pdf) PdfViewerScreen(db,id,page) { pdf=false }
            else Column(Modifier.fillMaxSize().systemBarsPadding().padding(14.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    TextButton(onClick=onClose) { Text("返回") }
                    Text(doc?.name ?: "来源已删除",Modifier.weight(1f),maxLines=2)
                    if(doc?.kind=="pdf") TextButton(onClick={pdf=true}) { Text("原始 PDF") }
                }
                val data by produceState("" to "读取中",page) {
                    value=withContext(Dispatchers.IO) { Library.unit(db,id,page) }
                }
                Row(verticalAlignment=Alignment.CenterVertically) {
                    TextButton(enabled=page>1,onClick={page--}) { Text("上一页") }
                    Text(Hybrid.location(doc?.kind.orEmpty(),page,data.first)+" · "+data.second+" · ${data.first.length} 字",Modifier.weight(1f),fontSize=12.sp)
                    TextButton(enabled=page<(doc?.pages ?: 0),onClick={page++}) { Text("下一页") }
                }
                val text=data.first
                val p=if(page!=initial || quote.isBlank()) -1 else if(text.startsWith(quote,offset)) offset else text.indexOf(quote)
                val scroll=rememberScrollState()
                val scope=rememberCoroutineScope()
                var moved by remember(page,text) { mutableStateOf(false) }
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(androidx.compose.ui.text.buildAnnotatedString {
                        append(text)
                        if(p>=0) addStyle(androidx.compose.ui.text.SpanStyle(background=AppColors.accent.copy(alpha=.3f)),p,p+quote.length)
                    },Modifier.verticalScroll(scroll),onTextLayout={ layout ->
                        if(!moved && p>=0) {
                            moved=true
                            val y=layout.getLineTop(layout.getLineForOffset(p)).toInt()
                            scope.launch { scroll.scrollTo(y) }
                        }
                    })
                }
            }
        }
    }
}

@Composable
fun EvidenceDeck(db:Db,row:ChatRow,json:String?,message:MessageRow?,busy:Boolean,changed:()->Unit,notice:(String)->Unit) {
    val refs=remember(json) { Knowledge.references(json) }
    if(refs.isEmpty()) return
    var expanded by androidx.compose.runtime.saveable.rememberSaveable(message?.id) { mutableStateOf(message==null || message.model=="原文检索" || message.state!="complete") }
    var show by remember { mutableStateOf<JSONObject?>(null) }
    var debug by remember { mutableStateOf(false) }
    var filter by remember { mutableIntStateOf(0) }
    var picked by remember(json) { mutableStateOf(emptySet<Long>()) }
    val count=refs.count { it.optBoolean("used") }
    val sent=refs.count { it.optBoolean("sent") }
    val statuses by produceState<Map<JSONObject,String>>(emptyMap(),json) {
        value=withContext(Dispatchers.IO) { refs.associateWith { Knowledge.stale(db,it) } }
    }
    val sorted=refs.sortedBy { if(it.optInt("n")>0) it.optInt("n") else Int.MAX_VALUE }
    if(statuses.any { it.value.isNotEmpty() }) Text("有来源已删除或版本待复核",color=AppColors.warn,fontSize=12.sp)
    TextButton(onClick={expanded=!expanded}) {
        Text("检索 ${refs.size} · 送入 $sent · 引用 $count "+if(expanded) "收起" else "查看原文",fontSize=12.sp)
    }
    if(expanded) {
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            listOf("全部原文","送入模型","正文引用").forEachIndexed { i,t ->
                TextButton(onClick={filter=i}) { Text(if(i==filter) "✓ $t" else t) }
            }
            TextButton(onClick={debug=!debug}) { Text("详情") }
        }
        if(debug) Text("候选 ${refs.first().optInt("candidates")} · 去重后 ${refs.size} · 相关度和上下文预算会限制送入数量",fontSize=11.sp)
        sorted.filter { filter==0 || it.optBoolean(if(filter==1) "sent" else "used") }.forEach { r ->
            val status=statuses[r].orEmpty()
            val num=r.optInt("n")
            val chunk=r.optLong("chunk")
            Card(Modifier.fillMaxWidth().padding(bottom=6.dp).clickable(enabled=status!="来源已删除") {show=r}) {
                Column(Modifier.padding(10.dp)) {
                    Text((if(num>0) "[$num] " else "")+Projects.sourceLabel(r)+" · "+r.optString("match"),fontSize=12.sp,color=AppColors.accent)
                    if(status.isNotBlank()) Text(status,color=AppColors.warn)
                    if(r.optBoolean("used") && message!=null) {
                        val claim=message.content.split(Regex("[。！？；\n]")).firstOrNull { "[$num]" in it }
                        if(claim!=null) Text("回答 · "+claim.take(160),fontSize=13.sp,color=AppColors.accent)
                        Text("原文",fontSize=11.sp)
                    }
                    Text(if(filter==0) r.optString("raw",r.optString("quote")) else r.optString("quote"),maxLines=6,fontSize=13.sp)
                    if(debug) Text("${r.optString("clip")}  语义 ${r.optString("dense")} · 融合 ${r.optString("score")}",fontSize=11.sp)
                    if(!busy && chunk!=0L && status!="来源已删除") Row {
                        for(key in listOf("pins","exclude")) {
                            val ids=Library.ids(db.getSetting("${key}_${row.id}"))
                            val label=if(key=="pins") "固定" else "排除"
                            TextButton(onClick={
                                val other=if(key=="pins") "exclude" else "pins"
                                db.setSetting("${other}_${row.id}",JSONArray(Library.ids(db.getSetting("${other}_${row.id}"))-chunk).toString())
                                db.setSetting("${key}_${row.id}",JSONArray(if(chunk in ids) ids-chunk else ids+chunk).toString())
                                changed()
                                notice("已更新，下次查询或重答生效")
                            }) { Text((if(chunk in ids) "取消" else "")+label) }
                        }
                        if(!r.optBoolean("used") && message!=null) TextButton(onClick={
                            picked=if(chunk in picked) picked-chunk else picked+chunk
                        }) { Text(if(chunk in picked) "✓ 已选" else "选入笔记") }
                        TextButton(onClick={show=r}) { Text("定位") }
                    }
                }
            }
        }
        if(message!=null && message.state=="complete") TextButton(onClick={
            if(count==0 && picked.isEmpty()) notice("请在原文下点「选入笔记」")
            else {
                Projects.save(db,row,message,refs,picked)
                notice("已收藏正文及 ${count+picked.size} 条引文")
                picked=emptySet()
            }
        }) { Text("收藏问答和引文（${count+picked.size}）") }
    }
    show?.let { r -> SourceReader(db,r.optLong("docId"),r.optInt("page"),r.optString("quote"),r.optInt("start")) { show=null } }
}
