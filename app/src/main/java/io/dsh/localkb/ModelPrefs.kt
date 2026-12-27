package io.dsh.localkb


/** 三类模型的“当前使用”选择。格式：local:<catalogId> / cloud:<cloudModelId>。 */
object ModelPrefs {

    const val KEY_CHAT = "sel_chat"
    const val KEY_VISION = "sel_vision"
    const val KEY_EMBED = "sel_embed"

    const val DEFAULT_CHAT = "local:qwen2.5-1.5b"
    const val DEFAULT_VISION = "local:qwen2vl-2b"
    const val DEFAULT_EMBED = "local:bge-small-zh"

    fun sel(db: Db, key: String, fallback: String): String =
        db.getSetting(key)?.takeIf { it.isNotBlank() } ?: fallback

    fun setSel(db: Db, key: String, value: String) {
        if (isCloud(value)) require(!AppNetwork.offline(db)) { "请先关闭本地离线模式" }
        else db.setSetting(key + "_local", value)
        db.setSetting(key, value)
    }

    private fun active(db: Db, key: String, fallback: String): String {
        val selected = sel(db, key, fallback)
        if (!isCloud(selected) || !AppNetwork.offline(db)) return selected
        return sel(db, key + "_local", fallback).takeIf { it=="disabled" || localModel(it) != null } ?: fallback
    }

    fun forTask(db:Db,privateTask:Boolean,vision:Boolean):String {
        val base=if(vision) visionSel(db) else chatSel(db)
        if(!privateTask || !isCloud(base)) return base
        val fallback=if(vision) DEFAULT_VISION else DEFAULT_CHAT
        val key=if(vision) KEY_VISION else KEY_CHAT
        return sel(db,key+"_local",fallback).takeUnless { isCloud(it) } ?: fallback
    }
    fun chatSel(db: Db) = active(db, KEY_CHAT, DEFAULT_CHAT)
    fun visionSel(db: Db) = active(db, KEY_VISION, DEFAULT_VISION)
    fun embedSel(db: Db): String = sel(db, KEY_EMBED, DEFAULT_EMBED)

    fun deactivated(db:Db,m:Catalog.Model) {
        val key=if(m.type==Catalog.TYPE_VISION) KEY_VISION else KEY_CHAT
        val fallback=if(key==KEY_CHAT) DEFAULT_CHAT else DEFAULT_VISION
        for(k in listOf(key,key+"_local")) {
            if(sel(db,k,fallback)=="local:${m.id}") db.setSetting(k,"disabled")
        }
    }

    fun isCloud(sel: String) = sel.startsWith("cloud:")

    fun cloudId(sel: String): Long? = sel.removePrefix("cloud:").toLongOrNull()

    fun localModel(sel: String): Catalog.Model? =
        if (sel.startsWith("local:")) Catalog.byId(sel.removePrefix("local:")) else null

    /** 选中的云端模型配置；若不是云端选择或记录缺失则返回 null。 */
    fun cloudModel(db: Db, sel: String): CloudModel? =
        if (isCloud(sel) && !AppNetwork.offline(db)) cloudId(sel)?.let { db.cloudModelById(it) } else null

    data class Choice(val selection: String, val endpoint: String, val model: String)
    fun resolveChat(db: Db, selection: String, choice: Choice? = null): CloudModel? {
        if (!isCloud(selection)) {
            require(localModel(selection)?.type == Catalog.TYPE_CHAT) { "请在模型中心安装并选择本地对话模型，或直接使用搜原文" }
            return null
        }
        check(!AppNetwork.offline(db)) { "本地离线模式已开启" }
        val row = cloudModel(db, selection)
        check(row != null && row.type == Catalog.TYPE_CHAT && row.baseUrl.isNotBlank() && row.model.isNotBlank() &&
            (choice == null || choice == Choice(selection, row.baseUrl, row.model))) {
            "所选云端模型已删除或修改，请重新选择"
        }
        return row
    }

    /** 把选中的云端配置同步到旧设置键（供旧代码/兼容读取）。 */
    fun syncLegacy(db: Db, chatSel: String, visionSel: String) {
        if (!isCloud(chatSel)) listOf("llm_base", "llm_key", "llm_model").forEach { db.setSetting(it, "") }
        if (!isCloud(visionSel)) listOf("vision_base", "vision_key", "vision_model").forEach { db.setSetting(it, "") }
        cloudModel(db, chatSel)?.let { m ->
            db.setSetting("llm_base", m.baseUrl)
            db.setSetting("llm_key", m.apiKey)
            db.setSetting("llm_model", m.model)
        }
        cloudModel(db, visionSel)?.let { m ->
            db.setSetting("vision_base", m.baseUrl)
            db.setSetting("vision_key", m.apiKey)
            db.setSetting("vision_model", m.model)
        }
    }
}
