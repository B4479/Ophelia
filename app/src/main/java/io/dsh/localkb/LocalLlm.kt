package io.dsh.localkb

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 端侧对话模型（llama.cpp + GGUF）。
 *
 * 提示词优先使用 GGUF 自带的对话模板（`tokenizer.chat_template`），
 * 由 native 调 `llama_chat_apply_template` 渲染；模型没有模板时才回退 ChatML。
 * 这样 Qwen / GLM / Gemma / Llama3 等不同家族都能正常对话，不会把
 * `<|im_start|>` 之类的控制标记当正文吐出来。
 */
object LocalLlm {

    init {
        System.loadLibrary("llama_bridge")
    }

    interface TokenSink {
        /** 返回 false 表示请求停止生成。 */
        fun onToken(text: String): Boolean
    }

    private external fun nativeVersion(): String
    private external fun nativeLoad(path: String, nThreads: Int, nCtx: Int): Long
    private external fun nativeFree(handle: Long)
    private external fun nativeChatTemplate(handle: Long): String
    private external fun nativeTokenCount(handle: Long, text: String): Int
    private external fun nativeApplyTemplate(
        handle: Long,
        roles: Array<String>,
        contents: Array<String>,
    ): String

    private external fun nativeGenerate(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        temp: Float,
        topP: Float,
        topK: Int,
        repPenalty: Float,
        sink: TokenSink?,
        stops: Array<String>,
    ): String

    @Volatile
    private var handle: Long = 0L

    @Volatile
    private var loadedPath: String? = null

    @Volatile
    private var chatTemplate: String = ""

    /** 模板里提取出的控制标记，作为停止序列传给 native。 */
    @Volatile
    private var templateStops: Array<String> = emptyArray()

    val version: String by lazy { runCatching { nativeVersion() }.getOrDefault("unavailable") }

    fun isReady(): Boolean = handle != 0L

    fun loadedModelPath(): String? = loadedPath

    /** 当前模型的对话模板描述，用于设置页展示。 */
    fun templateInfo(): String = when {
        !isReady() -> "未加载"
        chatTemplate.isNotBlank() -> "模型自带模板"
        else -> "内置 ChatML"
    }

    @Synchronized
    fun load(modelPath: String, threads: Int = 4, nCtx: Int = 4096): Boolean {
        if (handle != 0L && loadedPath == modelPath) return true
        unload()
        val t0 = System.currentTimeMillis()
        val h = nativeLoad(modelPath, threads, nCtx)
        if (h == 0L) return false
        handle = h
        loadedPath = modelPath
        chatTemplate = runCatching { nativeChatTemplate(h) }.getOrDefault("")
        templateStops = deriveStops(chatTemplate)
        Log.i(
            "LocalLlm",
            "loaded in ${System.currentTimeMillis() - t0}ms: $modelPath | template=" +
                (if (chatTemplate.isBlank()) "none(chatml)" else "builtin") +
                " | stops=${templateStops.size}"
        )
        return true
    }

    @Synchronized
    fun unload() {
        if (handle != 0L) {
            runCatching { nativeFree(handle) }
            handle = 0L
            loadedPath = null
            chatTemplate = ""
            templateStops = emptyArray()
        }
    }

    private const val N_CTX = 4096
    private const val SAFETY = 220

    /** 兜底停止标记（native 侧还有一份，双保险）。 */
    private val FALLBACK_STOPS = arrayOf(
        "<|im_end|>", "<|im_start|>", "<|endoftext|>", "<|eot_id|>",
        "<start_of_turn>", "<end_of_turn>", "</s>", "[gMASK]", "<sop>",
        "<|user|>", "<|assistant|>", "<|system|>",
    )

    /** 从模板文本里抠出 `<|xxx|>` / `<xxx>` / `[gMASK]` 形式的标记。 */
    private fun deriveStops(template: String): Array<String> {
        if (template.isBlank()) return FALLBACK_STOPS
        val found = LinkedHashSet<String>()
        Regex("<\\|[^|<>\\s]{1,32}\\|>").findAll(template).forEach { found.add(it.value) }
        Regex("</?[a-zA-Z_]{2,32}>").findAll(template).forEach { found.add(it.value) }
        Regex("\\[[a-zA-Z]{2,16}\\]").findAll(template).forEach { found.add(it.value) }
        // 只保留“结束”或“开头”类标记会太保守，模板里出现的都当停止标记更安全
        found.addAll(FALLBACK_STOPS)
        return found.toTypedArray()
    }

    /** 去掉正文里残留的模板标记（模型偶尔会吐）。 */
    private fun sanitize(text: String): String {
        var s = text
        for (m in templateStops) {
            if (m.isBlank()) continue
            val idx = s.indexOf(m)
            if (idx >= 0) s = s.substring(0, idx)
        }
        return s.trim()
    }

    /** ChatML 兜底（模型没有自带模板时用）。 */
    private fun chatMl(messages: List<Pair<String, String>>): String {
        val sb = StringBuilder()
        for ((role, content) in messages) {
            sb.append("<|im_start|>").append(role).append('\n')
                .append(content).append("<|im_end|>\n")
        }
        sb.append("<|im_start|>assistant\n")
        return sb.toString()
    }

    private fun render(messages: List<Pair<String, String>>): String {
        if (chatTemplate.isNotBlank()) {
            val roles = messages.map { it.first }.toTypedArray()
            val contents = messages.map { it.second }.toTypedArray()
            val out = runCatching { nativeApplyTemplate(handle, roles, contents) }.getOrDefault("")
            if (out.isNotBlank()) return out
            Log.w("LocalLlm", "applyTemplate failed, fallback to ChatML")
        }
        return chatMl(messages)
    }

    /**
     * 本地对话。onToken 会在生成过程中被反复调用（在调用线程上），可用于流式显示。
     */
    @Synchronized
    fun chat(
        context: Context,
        system: String,
        history: List<Pair<String, String>>,
        user: String,
        maxTokens: Int = 256,
        temperature: Float = 0.8f,
        modelFile: java.io.File? = null,
        params: GenParams? = null,
        cancelled: () -> Boolean = { false },
        passages: List<Hit> = emptyList(),
        attachment: String = "",
        onPacked: (ContextBuilder.Packed) -> Unit = {},
        onToken: ((String) -> Boolean)? = null,
    ): Result<String> {
        if (cancelled()) return Result.failure(java.util.concurrent.CancellationException("已停止生成"))
        val effective = params ?: GenParams(maxTokens = maxTokens, temperature = temperature.toDouble())
        val tokenLimit = effective.maxTokens.coerceIn(1, N_CTX / 2)
        val file = modelFile ?: LocalModels.file(context, LocalModels.chat(context))
        if (!file.isFile) return Result.failure(IllegalStateException("本地对话模型未安装"))
        if (!isReady() || loadedPath != file.absolutePath) {
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
            if (!load(file.absolutePath, threads, N_CTX)) {
                return Result.failure(IllegalStateException("本地模型加载失败"))
            }
        }
        if (cancelled()) return Result.failure(java.util.concurrent.CancellationException("已停止生成"))
        val extraStops = (templateStops.toList() + effective.stop).filter { it.isNotEmpty() }.distinct().toTypedArray()
        val packed = runCatching {
            ContextBuilder.pack(system, history, user, attachment, passages, N_CTX - tokenLimit - SAFETY, ::render) {
                nativeTokenCount(handle, it)
            }
        }.getOrElse { return Result.failure(it) }
        if (cancelled()) return Result.failure(java.util.concurrent.CancellationException("已停止生成"))
        onPacked(packed)
        val prompt = packed.prompt
        val sink = object : TokenSink {
            override fun onToken(text: String): Boolean = !cancelled() && (onToken?.invoke(text) ?: true)
        }
        val t0 = System.currentTimeMillis()
        val out = runCatching {
            nativeGenerate(handle, prompt, tokenLimit, effective.temperature.toFloat(), effective.topP.toFloat(), effective.topK, effective.repPenalty.toFloat(), sink, extraStops)
        }.getOrElse { return Result.failure(it) }
        val clean = sanitize(out)
        if (clean.isBlank() && !cancelled()) return Result.failure(IllegalStateException("本地模型未能生成回答，请检查模型或缩短输入"))
        val elapsed = System.currentTimeMillis() - t0
        Log.i("LocalLlm", "generated ${clean.length} chars in ${elapsed}ms")
        return Result.success(clean)
    }
}
