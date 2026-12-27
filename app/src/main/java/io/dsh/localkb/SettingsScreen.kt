package io.dsh.localkb

import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.concurrent.TimeUnit

private val SBg: Color get() = AppColors.bg
private val SCard: Color get() = AppColors.card
private val SAccent: Color get() = AppColors.accent
private val SMuted: Color get() = AppColors.muted

/** 设置中心：模块化入口，后续模块直接往里加。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(db: Db, tts: TtsPlayer, onBack: () -> Unit, initialPage: String = "root") {
    var page by remember { mutableStateOf(initialPage) }

    when (page) {
        "voice" -> VoiceSettingsScreen(db, tts) { page = "root" }
        "sources" -> ModelSourcesScreen(db) { page = "root" }
        "model" -> ModelCenterScreen(db) { page = "root" }
        "characters" -> CharacterScreen(db) { page = "root" }
        "profile" -> ProfileScreen(db) { page = "root" }
        "backup" -> BackupScreen(db) { page = "root" }
        "logs" -> DebugLogScreen(db) { page = "root" }
        "theme" -> ThemeScreen(db) { page = "root" }
        "genparams" -> GlobalGenParamsScreen(db) { page = "root" }
        else -> SettingsHome(db, onBack) { page = it }
    }
}

private fun themeSubtitle(): String {
    val fam = when (AppColors.family) {
        AppColors.F_OLIVE -> "奶油橄榄"
        AppColors.F_WARM -> "暖白·暖纸"
        else -> "黑白灰蓝"
    }
    return if (AppColors.follow) "$fam · 跟随系统"
    else fam + " · " + if (AppColors.mode == "dark") "深色" else "浅色"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsHome(db: Db, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val context = LocalContext.current
    val voiceCount = remember { TtsVoices.list(context).size }
    var offline by remember { mutableStateOf(AppNetwork.offline(db)) }
    val modelText = remember(offline) {
        val sel = ModelPrefs.chatSel(db)
        ModelPrefs.localModel(sel)?.let { "本地 · " + it.name }
            ?: ModelPrefs.cloudModel(db, sel)?.let { "云端 · " + it.name } ?: "未配置"
    }
    val charCount = remember { runCatching { db.listCharacters().size }.getOrDefault(0) }
    val loreCount = remember { runCatching { db.listLorebooks().size }.getOrDefault(0) }

    Scaffold(
        containerColor = SBg,
        topBar = {
            TopAppBar(
                title = { Text("设置", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = AppColors.text)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = SBg, titleContentColor = AppColors.text)
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("本地离线模式", color = AppColors.text, fontWeight = FontWeight.SemiBold)
                    Text(if (offline) "关闭后恢复原模型。离线期间的消息和附件继续留在本机。" else "开启后阻止云端聊天、识图、摘要和下载",
                        color = AppColors.muted, fontSize = 12.sp)
                }
                Switch(checked = offline, onCheckedChange = { AppNetwork.setOffline(db, it); offline = it })
            }
            Spacer(Modifier.height(10.dp))
            ModuleRow(Icons.Filled.Settings, "备份与清理", "加密导出、恢复数据和清理残留附件") { onOpen("backup") }
            Spacer(Modifier.height(10.dp))
            ModuleRow(
                icon = Icons.Filled.AccountCircle,
                title = "个人主页",
                subtitle = "昵称：${ProfileStore.displayName(db)}" + if (ProfileStore.isEnabled(db)) "" else "（身份设定已关闭）",
                onClick = { onOpen("profile") }
            )
            Spacer(Modifier.height(10.dp))
            ModuleRow(
                icon = Icons.Filled.RecordVoiceOver,
                title = "音色",
                subtitle = "已导入 ${voiceCount} 个声音包",
                onClick = { onOpen("voice") }
            )
            Spacer(Modifier.height(10.dp))
            ModuleRow(
                icon = Icons.Filled.SmartToy,
                title = "模型选择",
                subtitle = "当前：$modelText",
                onClick = { onOpen("model") }
            )
            Spacer(Modifier.height(10.dp))
            ModuleRow(
                icon = Icons.Filled.Tune,
                title = "生成参数（全局）",
                subtitle = "温度 ${GenParamsStore.global(db).temperature} · 长度 ${GenParamsStore.global(db).maxTokens}",
                onClick = { onOpen("genparams") }
            )
            Spacer(Modifier.height(10.dp))
            ModuleRow(
                icon = Icons.Filled.Palette,
                title = "配色方案",
                subtitle = themeSubtitle(),
                onClick = { onOpen("theme") }
            )
            Spacer(Modifier.height(10.dp))
            ModuleRow(
                icon = Icons.Filled.Person,
                title = "角色卡/世界书",
                subtitle = "$charCount 张角色卡 · $loreCount 个集锦",
                onClick = { onOpen("characters") }
            )

            Spacer(Modifier.height(10.dp))
            ModuleRow(
                icon = Icons.Filled.BugReport,
                title = "调试日志",
                subtitle = "记录消息操作（朗读/复制/重生成/分支/修改/删除）",
                onClick = { onOpen("logs") }
            )

            Spacer(Modifier.height(10.dp))
            ModuleRow(icon=Icons.Filled.Tune,title="高级 · 下载地址收藏",
                subtitle="仅保存地址供参考，不会安装模型",onClick={onOpen("sources")})
        }
    }
}

@Composable
private fun ModuleRow(icon: ImageVector, title: String, subtitle: String, onClick: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = SCard),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = SAccent, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = AppColors.text, fontSize = 16.sp)
                Spacer(Modifier.height(2.dp))
                Text(subtitle, color = SMuted, fontSize = 12.sp)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = AppColors.muted)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoiceSettingsScreen(db: Db, tts: TtsPlayer, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var voices by remember { mutableStateOf(TtsVoices.list(context)) }
    var msg by remember { mutableStateOf<String?>(null) }
    var importing by remember { mutableStateOf(false) }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            importing = true
            val r = withContext(Dispatchers.IO) {
                TtsVoices.importZip(context, uri) { p -> msg = p }
            }
            importing = false
            if (r.isSuccess) {
                voices = TtsVoices.list(context)
                msg = "已导入：${r.getOrNull()?.name}"
            } else {
                msg = "导入失败：${r.exceptionOrNull()?.message}"
            }
        }
    }

    Scaffold(
        containerColor = SBg,
        topBar = {
            TopAppBar(
                title = { Text("音色", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = AppColors.text)
                    }
                },
                actions = {
                    TextButton(onClick = { importer.launch(arrayOf("application/zip", "application/octet-stream")) }, enabled = !importing) {
                        Text(if (importing) "导入中…" else "导入声音包", color = SAccent, fontSize = 13.sp)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = SBg, titleContentColor = AppColors.text)
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 16.dp)) {
            // 朗读动作描写（置顶）
            var readActions by remember { mutableStateOf(db.getSetting("tts_read_actions") == "1") }
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(AppColors.card)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("朗读动作描写", color = AppColors.text, fontSize = 14.sp)
                    Text(
                        if (readActions) "括号和 *…* 里的内容也会读出来" else "跳过（）、()、【】和 *…* 里的动作描写",
                        color = AppColors.muted, fontSize = 11.sp
                    )
                }
                Switch(
                    checked = readActions,
                    onCheckedChange = { v ->
                        readActions = v
                        db.setSetting("tts_read_actions", if (v) "1" else "0")
                    }
                )
            }
            Spacer(Modifier.height(10.dp))
            if (voices.isEmpty()) {
                Text(
                    "还没有声音包。\n点右上角「导入声音包」选一个 *_voice.zip（约 320MB）。",
                    color = SMuted, fontSize = 13.sp
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(voices) { v ->
                        Card(
                            colors = CardDefaults.cardColors(containerColor = SCard),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(v.name, color = AppColors.text, fontSize = 15.sp, modifier = Modifier.weight(1f))
                                TextButton(onClick = { tts.speak("这是一段语音合成测试。", v) }) {
                                    Text("试听", fontSize = 12.sp, color = SAccent)
                                }
                                if (v.owned) IconButton(onClick = {
                                    scope.launch {
                                        val deleted = withContext(Dispatchers.IO) { tts.deleteVoice(v) }
                                        if (!deleted) msg = "无法删除该声音包"
                                        voices = TtsVoices.list(context)
                                    }
                                }) { Icon(Icons.Filled.Delete, "删除", tint = SMuted, modifier = Modifier.size(18.dp)) }
                                else Text("外部只读", color = SMuted, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            msg?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = SAccent, fontSize = 12.sp)
            }
            tts.status?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, color = AppColors.warn, fontSize = 11.sp)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GlobalGenParamsScreen(db: Db, onBack: () -> Unit) {
    var p by remember { mutableStateOf(GenParamsStore.global(db)) }
    fun save(next: GenParams) {
        p = next
        GenParamsStore.saveGlobal(db, next)
    }
    Scaffold(
        containerColor = SBg,
        topBar = {
            TopAppBar(
                title = { Text("生成参数（全局）", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = AppColors.text)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = SBg, titleContentColor = AppColors.text)
            )
        }
    ) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Text(
                "所有“跟随全局”的会话都用这套参数；单个会话可在对话顶栏的滑杆里单独覆盖。",
                color = AppColors.muted, fontSize = 11.sp
            )
            Spacer(Modifier.height(10.dp))
            SliderRow("温度", p.temperature.toFloat(), 0f..1.5f, String.format(java.util.Locale.ROOT,"%.2f", p.temperature)) {
                save(p.copy(temperature = it.toDouble()))
            }
            SliderRow("top_p", p.topP.toFloat(), 0.1f..1f, String.format(java.util.Locale.ROOT,"%.2f", p.topP)) {
                save(p.copy(topP = it.toDouble()))
            }
            SliderRow("top_k", p.topK.toFloat(), 0f..100f, "${p.topK}") {
                save(p.copy(topK = it.toInt()))
            }
            Text("top_k 仅本地模型生效", color = AppColors.muted, fontSize = 10.sp)
            SliderRow("最大输出", p.maxTokens.toFloat(), 64f..2048f, "${p.maxTokens}") {
                save(p.copy(maxTokens = (it / 16).toInt() * 16))
            }
            SliderRow("重复惩罚", p.repPenalty.toFloat(), 1f..1.5f, String.format(java.util.Locale.ROOT,"%.2f", p.repPenalty)) {
                save(p.copy(repPenalty = it.toDouble()))
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = p.stop.joinToString("\n"),
                onValueChange = { text ->
                    save(p.copy(stop = text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }))
                },
                label = { Text("停止词（每行一个）") },
                minLines = 2, maxLines = 4,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(14.dp))
            TextButton(onClick = { save(GenParams()) }) {
                Text("恢复默认", color = AppColors.muted, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun SliderRow(label: String, value: Float, range: ClosedFloatingPointRange<Float>, show: String, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = AppColors.text, fontSize = 13.sp, modifier = Modifier.width(74.dp))
        Slider(value = value, onValueChange = onChange, valueRange = range, modifier = Modifier.weight(1f))
        Text(show, color = AppColors.muted, fontSize = 12.sp, modifier = Modifier.width(52.dp))
    }
}
