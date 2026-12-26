package io.dsh.localkb

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

private class CreateBackup : ActivityResultContracts.CreateDocument("application/octet-stream") {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(DocumentsContract.EXTRA_INITIAL_URI,
            DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Documents"))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupScreen(db: Db, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var vectors by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<DataBackup.Preview?>(null) }
    var allowMissing by remember { mutableStateOf(false) }
    var cleanup by remember { mutableStateOf<Pair<Int, Long>?>(null) }
    val currentPreview by rememberUpdatedState(preview)

    DisposableEffect(Unit) { onDispose { currentPreview?.let { p -> kotlin.concurrent.thread { p.close() } } } }
    BackHandler { if (!busy) onBack() }

    fun runTask(label: String, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        status = label
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                status = when (e) {
                    is SecurityException -> "系统未授权此位置，请改选设备存储中的 Documents（文档）目录"
                    is IllegalStateException -> e.message ?: "操作未完成"
                    is java.io.FileNotFoundException -> "无法打开文件，请重新选择"
                    is java.io.IOException -> "文件不完整或读写失败，请检查存储空间"
                    else -> "操作未完成，请检查密码、文件版本与完整性"
                }
            } finally { busy = false }
        }
    }

    val export = rememberLauncherForActivityResult(remember { CreateBackup() }) { uri ->
        if (uri != null) runTask("正在加密导出，请保持应用打开…") {
            val secret = password.toCharArray()
            try {
                val missing = withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")) { "无法写入所选位置" }
                        .use { DataBackup.export(context,db,secret,it,vectors) { details -> status=details } }
                }
                status = "导出完成，缺少 $missing 个引用文件。请妥善保管密码，用导入预览核对。"
                password = ""
                confirm = ""
            } finally { secret.fill(' ') }
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runTask("正在解密并校验，当前数据保持不变…") {
            val secret = password.toCharArray()
            try {
                allowMissing = false
                preview = withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openInputStream(uri)) { "无法读取文件" }
                        .use { DataBackup.preview(context, db, secret, it) }
                }
                password = ""
                confirm = ""
                status = "已完成校验"
            } finally { secret.fill(' ') }
        }
    }
    Scaffold(containerColor = AppColors.bg, topBar = {
        TopAppBar(title = { Text("备份与清理") }, navigationIcon = {
            IconButton(enabled = !busy, onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
        })
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("加密备份", style = MaterialTheme.typography.titleLarge, color = AppColors.text)
            Text("包含对话、记忆、已关联的附件、资料与索引、角色、世界书、个人设置和导入的音色。排除 API 密钥、调试日志、外部文件和下载的模型。换机后请重新配置密钥并下载模型。",
                color = AppColors.muted)
            Text("密码至少 8 个字符，遗失后无法恢复。建议选择设备存储中的 Documents（文档）目录。", color = AppColors.text)
        ToggleLine("包含向量索引（取消可减小备份，恢复后可从原件重建）",vectors) { if(!busy) vectors=it }
            OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text("备份密码") },
                enabled = !busy, modifier = Modifier.fillMaxWidth(), singleLine = true,
                visualTransformation = PasswordVisualTransformation())
            OutlinedTextField(value = confirm, onValueChange = { confirm = it }, label = { Text("导出时再次输入密码") },
                enabled = !busy, modifier = Modifier.fillMaxWidth(), singleLine = true,
                isError = confirm.isNotEmpty() && confirm != password, visualTransformation = PasswordVisualTransformation())
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(enabled = !busy && password.length >= 8 && password == confirm,
                    onClick = { export.launch("Ophelia-" + System.currentTimeMillis() + ".ophelia") }) { Text("加密导出") }
                OutlinedButton(enabled = !busy && password.length >= 8,
                    onClick = { open.launch(arrayOf("*/*")) }) { Text("导入并预览") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotBlank()) Text(status, color = AppColors.text)
            HorizontalDivider()
            Text("清理附件", style = MaterialTheme.typography.titleLarge, color = AppColors.text)
            Text("仅扫描超过 24 小时且没有任何消息引用的附件。其他会话和分支仍在使用的文件会保留。",
                color = AppColors.muted)
            OutlinedButton(enabled = !busy, onClick = {
                runTask("正在检查附件…") {
                    val result = withContext(Dispatchers.IO) { db.cleanupAttachments(preview = true) }
                    status = if (result.first == 0) "没有可清理的附件" else ""
                    if (result.first > 0) cleanup = result
                }
            }) { Text("扫描残留附件") }
        }
    }
    preview?.let { p ->
        fun dismiss() { kotlin.concurrent.thread { p.close() }; preview = null; status = "已取消恢复，原有数据未变更" }
        AlertDialog(onDismissRequest = { if (!busy) dismiss() }, title = { Text("恢复前确认") },
            text = { Column { Text("共 " + p.chats + " 个会话、" + p.messages + " 条消息、" + p.documents +
                " 份资料、" + p.books + " 本世界书和 " + p.files + " 个文件（" +
                Formatter.formatFileSize(context, p.bytes) + "）。\n\n" +
                "恢复将替换当前数据并清除本机 API 密钥，建议先另存当前备份。完成后自动开启离线模式。")
                if (p.missing > 0) {
                    Text("备份内缺少 " + p.missing + " 个关联文件，恢复后这些文件无法打开。", color = AppColors.danger)
                    Row { Checkbox(checked = allowMissing, onCheckedChange = { allowMissing = it })
                        Text("我接受缺失文件，仅恢复可用的数据") }
                }
            } },
            confirmButton = {
                Button(enabled = !busy && (p.missing == 0 || allowMissing), onClick = {
                    preview = null
                    runTask("正在恢复，请保持应用打开…") {
                        AudioHub.tts(context).resetForRestore()
                        AudioHub.ambience(context).stop()
                        withContext(Dispatchers.IO + NonCancellable) {
                            p.use { DataBackup.restore(context, db, it, allowMissing) }
                        }
                        status = "恢复完成，已开启本地离线模式"
                        Toast.makeText(context, status, Toast.LENGTH_LONG).show()
                        (context as? Activity)?.recreate() ?: onBack()
                    }
                }) { Text("确认替换") }
            }, dismissButton = { TextButton(enabled = !busy, onClick = { dismiss() }) { Text("取消") } })
    }
    cleanup?.let { result ->
        AlertDialog(onDismissRequest = { cleanup = null }, title = { Text("清理残留附件") },
            text = { Text("确认删除 " + result.first + " 个文件，共 " + Formatter.formatFileSize(context, result.second) + "？") },
            confirmButton = { TextButton(onClick = {
                cleanup = null
                runTask("正在重新确认引用并清理…") {
                    val removed = withContext(Dispatchers.IO) { db.cleanupAttachments() }
                    status = "已清理 " + removed.first + " 个附件，释放 " + Formatter.formatFileSize(context, removed.second)
                }
            }) { Text("清理") } }, dismissButton = { TextButton(onClick = { cleanup = null }) { Text("取消") } })
    }
}
