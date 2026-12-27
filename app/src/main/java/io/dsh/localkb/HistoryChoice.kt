package io.dsh.localkb

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred

internal data class HistoryDecision(val local:Boolean,val ids:Set<Long>)
internal class HistoryChoice(val rows:List<MessageRow>) {
    val result=CompletableDeferred<HistoryDecision?>()
}
@Composable
internal fun HistoryChoiceDialog(request:HistoryChoice, finish:(HistoryDecision?)->Unit) {
    var selected by remember(request) { mutableStateOf(emptySet<Long>()) }
    AlertDialog(onDismissRequest={finish(null)},title={Text("切换到云端回答")},
        text={Column(Modifier.heightIn(max=360.dp).verticalScroll(rememberScrollState())) {
            Text("已隔离本机历史。默认只发送本轮问题、所需设置与资料。可以选择以下允许发送的旧消息，包括其附件摘录。")
            request.rows.forEach { row ->
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(row.id in selected,{ selected=if(it) selected+row.id else selected-row.id })
                    Text(ContextBuilder.message(row).take(120))
                }
            }
        }},
        confirmButton={TextButton(onClick={finish(HistoryDecision(false,selected))}) {
            Text(if(selected.isEmpty()) "只发本轮" else "携带 ${selected.size} 条历史")
        }},
        dismissButton={TextButton(onClick={finish(HistoryDecision(true,emptySet()))}) { Text("本地回答") }})
}
