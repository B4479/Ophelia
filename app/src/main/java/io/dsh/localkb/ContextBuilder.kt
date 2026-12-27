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

    fun excerpt(hit: Hit,query: String,limit: Int): Hit {
        val text=hit.text
        if(text.length<=limit) return hit
        val focus=hit.synonym?.let { word -> Synonyms.focus(text,word,query) ?: Hybrid.focus(text,word) }
            ?: Hybrid.focus(text,query)
        val center=focus?.first ?: 0
        if(focus!=null && focus.last-center+1>limit) return hit.copy(text="")
        var start=(center-limit/3).coerceIn(0,text.length-limit)
        val stop=text.lastIndexOfAny(charArrayOf('。','\n','！','？'),center-1)
        if(stop>=0 && center-stop<limit/2) start=(stop+1).coerceAtMost(text.length-limit)
        if(focus!=null) start=maxOf(start,focus.last-limit+1).coerceAtMost(center)
        if(start>0 && text[start].isLowSurrogate()) start--
        var end=(start+limit).coerceAtMost(text.length)
        if(text[end-1].isHighSurrogate()) end--
        if(focus!=null && (focus.first<start || focus.last>=end)) return hit.copy(text="")
        return hit.copy(text=text.substring(start,end),position=hit.position+start)
    }

    /** 返回的 text 就是实际发送的 text，引用与预算均使用这一列表。 */
    fun hits(hits: List<Hit>, perChunk: Int, budget: Int, maxHits: Int, query: String=""): List<Hit> {
        val included = ArrayList<Hit>()
        var remaining = budget
        for (hit in hits.take(maxHits.coerceAtLeast(0))) {
            val overhead = hit.docName.length + 32
            val available = minOf(perChunk, remaining - overhead)
            if (available <= 0) break
            val slice=excerpt(hit,query,available)
            val text=slice.text
            if(text.isBlank()) continue
            included.add(slice)
            remaining -= overhead + text.length
        }
        return included
    }

    fun question(text: String, hits: List<Hit>): String {
        if (hits.isEmpty()) return text
        return "问题：" + text + "\n\n资料片段：\n" + hits.mapIndexed { i, h ->
            "[${i+1}]《${h.docName}》 ${h.version} ${h.location}\n${h.text}"
        }.joinToString("\n\n")
    }

    data class Packed(val prompt: String, val included: List<Hit>, val attachmentClipped: Boolean)

    /** 按实际套用聊天模板后的令牌数分配预算，绝不裁掉问题。 */
    fun pack(
        system: String, history: List<Pair<String, String>>, user: String, attachment: String,
        candidates: List<Hit>, budget: Int, render: (List<Pair<String, String>>) -> String,
        count: (String) -> Int
    ): Packed {
        var prefix = ""
        var extra = ""
        var prior = emptyList<Pair<String, String>>()
        val hits = mutableListOf<Hit>()
        fun assemble() = render(buildList {
            if (prefix.isNotBlank()) add("system" to prefix)
            addAll(prior)
            add("user" to question(user + extra, hits))
        })
        fun fits(): Boolean {
            val n = count(assemble())
            check(n > 0) { "模型无法计算上下文长度，请检查模型文件" }
            return n <= budget
        }
        require(fits()) { "问题超出本地模型上下文，请缩短问题或降低最大输出长度" }
        fun fitText(text: String, set: (String) -> Unit) {
            if (text.isEmpty()) return
            set(text)
            if (fits()) return
            var lo = 0
            var hi = text.length
            while (hi - lo > 1) {
                val mid = (lo + hi) / 2
                set(PromptPolicy.trim(text, mid))
                if (fits()) lo = mid else hi = mid
            }
            set(PromptPolicy.trim(text, lo))
        }
        fitText(system.take(240)) { prefix=it }
        for(hit in candidates) {
            hits.add(hit)
            if(!fits()) hits.removeAt(hits.lastIndex)
        }
        if(system.length>240) fitText(system) { prefix=it }
        fitText(attachment) { extra = it }
        if (attachment.isNotBlank() && hits.isEmpty()) require(extra.length >= minOf(attachment.length, 32)) {
            "上下文不足以读取附件，请缩短问题或降低最大输出长度"
        }
        // 只保留从用户发言开始的完整历史。
        val recent = history.takeLast(12)
        for (i in recent.indices) {
            if (recent[i].first != "user") continue
            prior = recent.drop(i)
            if (fits()) break
            prior = emptyList()
        }
        val prompt = assemble()
        check(count(prompt) in 1..budget) { "上下文超限，请缩短问题" }
        return Packed(prompt, hits.toList(), extra != attachment)
    }
}
