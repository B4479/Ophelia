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
        if(chat.mode=="work" || (provider=="cloud" && (cfg==null || cfg.apiKey.isBlank()))) return null
        // A prior summary may itself contain offline material.
        if(provider=="cloud" && (db.hasPrivateHistory(chat.id) || AppNetwork.offline(db))) return null
        val revision = db.chatRevision(chat.id) ?: return null
        val end = db.messages(chat.id, 1).lastOrNull()?.id ?: return null
        val ids = db.historyIdsTo(chat.id, end)
        val latest = db.latestSummary(chat.id, ids.toHashSet())
        val next = ids.dropLast(KEEP_RECENT).asSequence().filter { it > (latest?.coveredTo ?: 0L) }.take(16).toList()
        if (next.size < minimum) return null
        val chunk=db.messagesByIds(chat.id,next).filter { it.state=="complete" && (provider!="cloud" || !it.deviceOnly) && (it.role=="user" || it.role=="assistant") }
        if (chunk.size < minimum) return null
        val previous = latest?.text?.let { "【已有摘要】\n$it\n\n" }.orEmpty()
        val perMessage = if (provider == "local") (2200 / chunk.size) else 1200
        val input = PromptPolicy.trim(previous, 600) + chunk.joinToString("\n") {
            it.role + "：" + PromptPolicy.trim(ContextBuilder.message(it), perMessage)
        }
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
