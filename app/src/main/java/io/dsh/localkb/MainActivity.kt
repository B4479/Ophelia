package io.dsh.localkb

import android.os.Bundle
import androidx.compose.foundation.verticalScroll
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import androidx.lifecycle.lifecycleScope
import kotlin.math.roundToInt

private val Bg: Color get() = AppColors.bg
private val CardBg: Color get() = AppColors.card
private val Accent: Color get() = AppColors.accent
private val Muted: Color get() = AppColors.muted

class MainActivity : ComponentActivity() {
    private var releaseModels:Job?=null
    override fun onStart() {
        super.onStart()
        releaseModels?.cancel()
    }
    override fun onStop() {
        super.onStop()
        if(!isChangingConfigurations) releaseModels=lifecycleScope.launch(Dispatchers.IO) {
            if(!isFinishing) delay(60000)
            ModelMemory.release()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android 15+ 强制 edge-to-edge：adjustResize 不再生效，必须自己处理 IME insets
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val db = Db(applicationContext)
        AppNetwork.refresh(db)
        // 首启引导状态必须在 UI 组合前落库，否则第一帧读不到标志位、弹窗不出现
        runCatching {
            val hasApi = !db.getSetting("llm_key").isNullOrBlank() || db.listCloudModels().isNotEmpty()
            val hasLocal = Catalog.MODELS.any {
                it.type == Catalog.TYPE_CHAT && Catalog.isInstalled(applicationContext, it)
            }
            db.ensureOnboardingState(hasApi || hasLocal)
        }

    setContent {
            AppColors.AppTheme {
                Surface(color = AppColors.bg, modifier = Modifier.fillMaxSize()) {
                    AppRoot(db,intent?.data?.takeIf { it.scheme=="ophelia" && it.host=="source" }?.pathSegments)
                }
            }
        }
    }
}

@Composable
private fun AppRoot(db: Db, link:List<String>?) {
    var opened by remember { mutableStateOf(link) }
    opened?.let { parts ->
        val doc=parts.getOrNull(0)?.toLongOrNull()
        val page=parts.getOrNull(1)?.toIntOrNull()
        if(doc!=null && page!=null && doc>0 && page>0) SourceReader(db,doc,page) {opened=null}
    }
    val context = LocalContext.current
    val tts = remember { AudioHub.tts(context) }
    val amb = remember { AudioHub.ambience(context) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            DataBackup.clearAbandonedPreviews(context)
            runCatching { db.verifySchema() }
            runCatching { ImportQueue.resumeAll(context, db) }
        }
    }
    DisposableEffect(Unit) {
        AudioHub.link(context)
        runCatching {
            amb.setVolume(db.getSetting("ambience_volume")?.toFloatOrNull() ?: 0.6f)
            if (db.getSetting("ambience_on") == "1" && !amb.playing) {
                val scenes = AmbienceStore.scan(context)
                val saved = db.getSetting("ambience_scene")
                (scenes.firstOrNull { it.name == saved } ?: scenes.firstOrNull())?.let { amb.setScene(it, true) }
            }
        }
        onDispose { /* 音频单例随进程存活，不在这里销毁 */ }
    }

    // 主题：启动读设置，之后随系统深浅色 / 用户选择实时应用
    val systemDark = isSystemInDarkTheme()
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { AppColors.load(db) }
        AppColors.applyTheme(systemDark)
    }
    LaunchedEffect(AppColors.family, AppColors.mode, AppColors.follow, systemDark) {
        AppColors.applyTheme(systemDark)
    }

    // 状态栏/导航栏图标颜色跟随主题深浅
    val view = LocalView.current
    val activity = LocalContext.current as? android.app.Activity
    LaunchedEffect(AppColors.bg) {
        val w = activity?.window ?: return@LaunchedEffect
        val controller = androidx.core.view.WindowCompat.getInsetsController(w, view)
        val light = !AppColors.isDark()
        controller.isAppearanceLightStatusBars = light
        controller.isAppearanceLightNavigationBars = light
    }

    var currentKb by remember { mutableStateOf<Kb?>(null) }
    var showChat by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var settingsPage by remember { mutableStateOf("root") }
    var activeId by remember { mutableStateOf<Long?>(null) }
    val kb=currentKb
    fun start(ids:List<Long>,mode:String) {
        val compare=mode=="多文档对比"
        val id=db.createChat(MODE_WORK,mode,null,null,kbs=org.json.JSONArray(ids).toString())
        db.setSetting("mode_$id",if(mode=="搜原文") mode else "严格资料")
        if(compare) db.setSetting("compare_$id","1")
        activeId=id
        showChat=true
    }
    when {
        showSettings -> SettingsScreen(db,tts,onBack={ showSettings=false;settingsPage="root" },initialPage=settingsPage)
        showChat -> ChatScreen(db,tts,amb,onOpenSettings={ page -> settingsPage=page;showSettings=true },
            initialId=activeId) { showChat=false; activeId=null }
        kb==null -> HomeScreen(db,{ id -> activeId=id;showChat=true },::start,{showSettings=true}) { currentKb=it }
        else -> ProjectScreen(db,kb,{ mode -> start(listOf(kb.id),mode) }) { currentKb=null }
    }
}

private data class KbRow(val kb: Kb, val docs: Int, val chunks: Int)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun HomeScreen(db: Db, onOpenChat: (Long?)->Unit, start:(List<Long>,String)->Unit,
                       settings:()->Unit, onOpen:(Kb)->Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var rows by remember { mutableStateOf(listOf<KbRow>()) }
    var showCreate by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var actionKb by remember { mutableStateOf<KbRow?>(null) }
    var editKb by remember { mutableStateOf<KbRow?>(null) }
    var deleteKb by remember { mutableStateOf<KbRow?>(null) }
    var editName by remember { mutableStateOf("") }
    var editNote by remember { mutableStateOf("") }
    var topkKb by remember { mutableStateOf<KbRow?>(null) }
    var topkValue by remember { mutableStateOf(5f) }
    var topkSaveJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun fetchRows(): List<KbRow> = withContext(Dispatchers.IO) {
        db.listKbs().map { KbRow(it, db.listDocs(it.id).size, db.chunkCount(it.id)) }
    }

    var recent by remember { mutableStateOf(emptyList<ChatRow>()) }
    var action by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf(emptySet<Long>()) }
    var cleanCopies by remember { mutableStateOf(true) }
    var orphanRows by remember { mutableStateOf(emptyList<Pair<Long,String>>()) }
    var showOrphans by remember { mutableStateOf(false) }
    if(showOrphans) AlertDialog(onDismissRequest={showOrphans=false},title={Text("已删除库的保留笔记")},
        text={LazyColumn(Modifier.heightIn(max=400.dp)) {
            items(orphanRows,key={it.first}) { (id,body) ->
                Text(body)
                TextButton(onClick={
                    db.writableDatabase.delete("project_note","id=?",arrayOf(id.toString()))
                    orphanRows=orphanRows.filterNot { it.first==id }
                    if(orphanRows.isEmpty()) showOrphans=false
                }) { Text("移除此笔记") }
            }
        }},confirmButton={TextButton(onClick={showOrphans=false}) { Text("关闭") }})
    var purge by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        rows=fetchRows()
        orphanRows=withContext(Dispatchers.IO) { Projects.orphanNotes(db) }
        recent=withContext(Dispatchers.IO) { db.listChats(MODE_WORK).filter { db.messageCount(it.id)>0 }.take(3) }
    }
    action?.let { mode ->
        AlertDialog(onDismissRequest={action=null},title={ Text("$mode · 选择知识库") },
            text={ Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                rows.forEach { row ->
                    ToggleLine(row.kb.name,row.kb.id in selected) {
                        selected=if(it) selected+row.kb.id else selected-row.kb.id
                    }
                }
            } },confirmButton={ TextButton(enabled=selected.isNotEmpty(),onClick={start(selected.toList(),mode)}) { Text("进入") } },
            dismissButton={TextButton(onClick={action=null}){ Text("取消") }})
    }

    Scaffold(
        containerColor = Bg,
        topBar = {
            TopAppBar(
                title = { Text("Ophelia", fontWeight = FontWeight.SemiBold) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Bg, titleContentColor = AppColors.text),
                actions = {
                    IconButton(onClick=settings) { Icon(Icons.Filled.Settings,"设置",tint=AppColors.text) }
                    IconButton(onClick={onOpenChat(null)}) {
                        Icon(Icons.Filled.Chat, contentDescription = "对话", tint = AppColors.text)
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showCreate = true }, containerColor = Accent) {
                Icon(Icons.Filled.Add, contentDescription = "新建知识库", tint = AppColors.onAccent)
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 16.dp)) {
            Actions { mode ->
                if(rows.isEmpty()) showCreate=true else if(rows.size==1) start(listOf(rows.first().kb.id),mode)
                else {selected=emptySet();action=mode}
            }
            if(orphanRows.isNotEmpty()) TextButton(onClick={showOrphans=true}) {
                Text("管理已删库的保留笔记（${orphanRows.size}）")
            }
            if (rows.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("还没有知识库，点右下角 + 新建一个", color = Muted)
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
                    if(recent.isNotEmpty()) item { Text("继续任务",color=Muted) }
                    items(recent) { chat ->
                        Text("↳ "+chat.title,color=Accent,modifier=Modifier.fillMaxWidth().clickable { onOpenChat(chat.id) }.padding(6.dp))
                    }
                    item { Text("知识库 · 长按管理",color=Muted) }
                    items(rows) { row ->
                        Card(
                            colors = CardDefaults.cardColors(containerColor = CardBg),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().combinedClickable(
                                onClick = { onOpen(row.kb) },
                                onLongClick = { actionKb = row }
                            )
                        ) {
                            Column(Modifier.padding(16.dp)) {
                                Text(row.kb.name, color = AppColors.text, fontSize = 17.sp, fontWeight = FontWeight.Medium)
                                val note = row.kb.note.orEmpty()
                                if (note.isNotBlank()) {
                                    Spacer(Modifier.height(2.dp))
                                    Text(note, color = AppColors.text, fontSize = 12.sp, maxLines = 2)
                                }
                                Spacer(Modifier.height(4.dp))
                                Text("${row.docs} 个文档 · ${row.chunks} 个片段", color = Muted, fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }
    }

    actionKb?.let { row ->
        AlertDialog(
            onDismissRequest = { actionKb = null },
            title = { Text(row.kb.name) },
            text = {
                Column {
                    ListItem(
                        headlineContent = { Text("修改", color = AppColors.text) },
                        supportingContent = { Text("修改名称与简介", color = Muted, fontSize = 12.sp) },
                        modifier = Modifier.clickable {
                            editName = row.kb.name
                            editNote = row.kb.note.orEmpty()
                            actionKb = null
                            editKb = row
                        }
                    )
                    ListItem(
                        headlineContent = { Text("每库候选数", color = AppColors.text) },
                        supportingContent = { Text("快速查找与对比模式可分别选择范围", color = Muted, fontSize = 12.sp) },
                        modifier = Modifier.clickable {
                            topkValue = row.kb.topK.toFloat()
                            actionKb = null
                            topkKb = row
                        }
                    )
                    ListItem(
                        headlineContent = { Text("删除", color = AppColors.danger) },
                        supportingContent = { Text("删除该知识库及其全部文档", color = Muted, fontSize = 12.sp) },
                        modifier = Modifier.clickable {
                            actionKb = null
                            purge=false;cleanCopies=true;deleteKb = row
                        }
                    )
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { actionKb = null }) { Text("取消") } }
        )
    }

    topkKb?.let { row ->
        AlertDialog(
            onDismissRequest = { topkKb = null },
            title = { Text("每库候选数 · ${row.kb.name}") },
            text = {
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("当前：${topkValue.roundToInt()} 条", color = Accent, fontSize = 13.sp)
                    }
                    Spacer(Modifier.height(4.dp))
                    Slider(
                        value = topkValue,
                        onValueChange = { v ->
                            topkValue = v
                            topkSaveJob?.cancel()
                            topkSaveJob = scope.launch {
                                delay(300)
                                withContext(Dispatchers.IO) {
                                    db.updateKbTopK(row.kb.id, v.roundToInt())
                                }
                                rows = fetchRows()
                            }
                        },
                        valueRange = 1f..10f,
                        steps = 8,
                        colors = SliderDefaults.colors(
                            thumbColor = Accent,
                            activeTrackColor = Accent,
                            inactiveTrackColor = AppColors.cardAlt
                        )
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("较少", color = Muted, fontSize = 11.sp)
                        Text("较多", color = Muted, fontSize = 11.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "候选经过去重和预算筛选后才会用于回答。",
                        color = AppColors.muted, fontSize = 11.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    topkValue = 5f
                    topkSaveJob?.cancel()
                    scope.launch {
                        withContext(Dispatchers.IO) { db.updateKbTopK(row.kb.id, 5) }
                        rows = fetchRows()
                    }
                }) { Text("恢复默认") }
            },
            dismissButton = { TextButton(onClick = { topkKb = null }) { Text("关闭") } }
        )
    }

    editKb?.let { row ->
        AlertDialog(
            onDismissRequest = { editKb = null },
            title = { Text("修改知识库") },
            text = {
                Column {
                    OutlinedTextField(
                        value = editName,
                        onValueChange = { editName = it },
                        label = { Text("名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = editNote,
                        onValueChange = { editNote = it },
                        label = { Text("简介（可选）") },
                        minLines = 2,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = editName.trim()
                    if (n.isNotEmpty()) {
                        scope.launch {
                            withContext(Dispatchers.IO) { db.updateKb(row.kb.id, n, editNote.trim()) }
                            editKb = null
                            rows = fetchRows()
                        }
                    }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editKb = null }) { Text("取消") } }
        )
    }

    deleteKb?.let { row ->
        AlertDialog(
            onDismissRequest = { deleteKb = null },
            title = { Text("删除知识库") },
            text = {
                Column {
                val copies=remember(row.kb.id) { Projects.copies(db,row.kb.id) }
                if(copies>0) {
                    ToggleLine("移除其他笔记中的本库引文（$copies 条笔记）",cleanCopies) { cleanCopies=it }
                    Text("其他库保留问答正文，可能仍包含本库信息。",fontSize=12.sp)
                }
                ToggleLine("同时删除关联任务全文和本库笔记",purge) {purge=it}
                Text(
                    "将删除《${row.kb.name}》及 ${row.docs} 个文档，影响 ${Library.affected(db,row.kb.id).size} 个关联任务。历史引用会标记失效。",
                    color = AppColors.text, fontSize = 14.sp
                )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            // 1) 先取消该库所有后台导入，避免删除后继续写入
                            ImportQueue.cancelAllForKb(context, db, row.kb.id)
                            if(purge) Projects.purge(db,row.kb.id,cleanCopies)
                            else if(cleanCopies) Projects.removeCopies(db,row.kb.id)
                            db.deleteKb(row.kb.id)
                        }
                        deleteKb = null
                        orphanRows=withContext(Dispatchers.IO) { Projects.orphanNotes(db) }
                        rows = fetchRows()
                    }
                }) { Text("确认删除", color = AppColors.danger) }
            },
            dismissButton = { TextButton(onClick = { deleteKb = null }) { Text("取消") } }
        )
    }

    if (showCreate) {
        AlertDialog(
            onDismissRequest = { showCreate = false },
            title = { Text("新建知识库") },
            text = {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("名称") }, singleLine = true)
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = name.trim()
                    if (n.isNotEmpty()) {
                        scope.launch {
                            withContext(Dispatchers.IO) { db.createKb(n) }
                            name = ""
                            showCreate = false
                            rows = fetchRows()
                        }
                    }
                }) { Text("创建") }
            },
            dismissButton = { TextButton(onClick = { showCreate = false }) { Text("取消") } }
        )
    }

}


internal fun queryName(context: android.content.Context, uri: android.net.Uri): String {
    var name = "文档.pdf"
    runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) name = c.getString(idx)
        }
    }
    return name
}
