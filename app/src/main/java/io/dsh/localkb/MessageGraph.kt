package io.dsh.localkb

/** 对话上下文始终沿选中节点的祖先链；不混入兄弟回答和未来消息。 */
object MessageGraph {
    fun ancestors(rows: List<MessageRow>, endId: Long?): List<MessageRow> {
        if (endId == null) return emptyList()
        val byId = rows.associateBy { it.id }
        // 旧版未保存 parent_id 的线性会话。
        if (rows.all { it.parentId == null }) return rows.filter { it.id <= endId }.sortedBy { it.id }
        val seen = HashSet<Long>()
        val result = ArrayList<MessageRow>()
        var next: Long? = endId
        while (next != null && seen.add(next)) {
            val row = byId[next] ?: break
            result.add(row)
            next = row.parentId
        }
        return result.asReversed()
    }

    fun descendants(rows: List<MessageRow>, root: Long): Set<Long> {
        if (rows.none { it.id == root }) return emptySet()
        val children = rows.groupBy { it.parentId }
        val result = LinkedHashSet<Long>()
        val pending = ArrayDeque<Long>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val id = pending.removeLast()
            if (result.add(id)) children[id]?.forEach { pending.add(it.id) }
        }
        return result
    }
}
