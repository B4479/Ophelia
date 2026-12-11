package io.dsh.localkb

import android.content.Context
import java.io.File

object ChatSummarizer {
    const val KEEP_RECENT = 12
    const val MIN_NEW = 8

    fun summarizeNow(context: Context, db: Db, chat: ChatRow, provider: String,
        cfg: Llm.Config?, localFile: File?): String? = summarize(context, db, chat, provider, cfg, localFile, 1)

    fun maybeSummarize(context: Context, db: Db, chat: ChatRow, provider: String,
        cfg: Llm.Config?, localFile: File?): String? = summarize(context, db, chat, provider, cfg, localFile, MIN_NEW)

    private fun summarize(context: Context, db: Db, chat: ChatRow, provider: String,
        cfg: Llm.Config?, localFile: File?, minimum: Int): String? {
        val revision = db.chatRevision(chat.id) ?: return null
        val end = db.messages(chat.id, 1).lastOrNull()?.id ?: return null
        val all = db.historyTo(chat.id, end).filter { it.role == "user" || it.role == "assistant" }
        val latest = db.latestSummary(chat.id)?.takeIf { summary -> all.any { it.id == summary.coveredTo } }
        val chunk = all.filter { it.id > (latest?.coveredTo ?: 0L) }.dropLast(KEEP_RECENT)
        if (chunk.size < minimum) return null
        val previous = latest?.text?.let { "【已有摘要】\n$it\n\n" }.orEmpty()
        val input = previous + chunk.joinToString("\n") { it.role + "：" + ContextBuilder.message(it) }
        val system = if (chat.mode == "work") "把工作对话压缩为结论、依据（保留引用）与待办。不要编造。"
            else "把对话整理为300字以内前情摘要，保留人物关系与关键事件。不要编造。"
        val summary = if (provider == "local") {
            if (localFile == null || !localFile.isFile) return null
            LocalLlm.chat(context, system, emptyList(), input, maxTokens = 320, modelFile = localFile).getOrNull()
        } else {
            if (cfg == null) return null
            Llm.chat(cfg, system, emptyList(), input, temperature = 0.3).getOrNull()
        }?.trim()?.takeIf { it.isNotBlank() } ?: return null
        if (db.chatRevision(chat.id) != revision) return null
        db.addSummary(chat.id, chunk.last().id, summary, revision)
        return summary
    }
}
