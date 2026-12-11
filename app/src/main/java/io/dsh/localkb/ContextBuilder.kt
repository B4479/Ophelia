package io.dsh.localkb

import org.json.JSONArray

object ContextBuilder {
    fun message(row: MessageRow): String {
        val attachments = runCatching { JSONArray(row.attachments ?: "[]") }.getOrNull()
        val parts = if (attachments == null) emptyList() else (0 until attachments.length()).mapNotNull { i ->
            val item = attachments.optJSONObject(i) ?: return@mapNotNull null
            val text = if (item.optString("type") == "file") item.optString("text") else item.optString("desc")
            text.takeIf { it.isNotBlank() }?.let { "[附件：" + item.optString("name", "图片") + "]\n" + it }
        }
        return (listOf(row.content) + parts).joinToString("\n\n")
    }

    /** 返回的 text 就是实际发送的 text，引用与预算均使用这一列表。 */
    fun hits(hits: List<Hit>, perChunk: Int, budget: Int, maxHits: Int): List<Hit> {
        val included = ArrayList<Hit>()
        var remaining = budget
        for (hit in hits.take(maxHits.coerceAtLeast(0))) {
            val overhead = hit.docName.length + 32
            val available = minOf(perChunk, remaining - overhead)
            if (available <= 0) break
            val text = PromptPolicy.trim(hit.text, available)
            if (text.isBlank()) continue
            included.add(hit.copy(text = text))
            remaining -= overhead + text.length
        }
        return included
    }
}
