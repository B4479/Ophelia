package io.dsh.localkb

/** One policy for first sends, retries and re-answering a branch. */
object ContextPolicy {
    data class History(val ids:Set<Long>, val rows:List<MessageRow>, val useMemory:Boolean)
    fun eligible(row:MessageRow, source:Sources, work:Boolean, cloud:Boolean, carry:Boolean):Boolean =
        row.state=="complete" && !(cloud && (row.deviceOnly || source.local)) &&
            (!work || row.scopeKey==source.key || (!cloud && carry && row.role=="user"))

    fun history(db:Db, chat:ChatRow, parent:Long?, source:Sources, cloud:Boolean,
                selected:Set<Long>?=null):History {
        val ids=db.historyIdsTo(chat.id,parent)
        check(ids.lastOrNull()==parent) { "问题已删除，请重新输入" }
        val work=chat.mode==MODE_WORK
        val carry=work && !cloud && !source.local && db.getSetting("carry_${chat.id}")=="1"
        val recent=db.messagesByIds(chat.id,ids.takeLast(if(work) 33 else 201))
        val current=recent.firstOrNull { it.id==parent }
        if(cloud) check(!source.local && current!=null && !current.deviceOnly && !AppNetwork.offline(db)) {
            "这条问题仅限本机，请使用本地模型或另起问题"
        }
        val rows=recent.filter { it.id!=parent && eligible(it,source,work,cloud,carry) &&
            (!cloud || selected==null || it.id in selected) }
        val memory=!work && (!cloud || selected==null && !db.hasPrivateHistory(chat.id))
        return History(if(memory) ids.toHashSet() else emptySet(),rows,memory)
    }
    fun pack(history:History,budget:Int) = PromptPolicy.fitHistory(
        history.rows.map { it.role to ContextBuilder.message(it) },budget)
}
