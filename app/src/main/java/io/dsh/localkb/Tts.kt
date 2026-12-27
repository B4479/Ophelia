package io.dsh.localkb

import android.content.Context
import android.content.res.AssetManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import com.moe.gsvtts.GsvEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import java.io.File
import java.util.zip.ZipInputStream

/** 声音包（一个目录 = 一种音色 / 一种语气）。 */
data class TtsVoice(val id: String, val name: String, val dir: File, val owned: Boolean = true)

object TtsAssets {
    private val FILES = listOf("charmap.txt", "p2s.txt", "phrases.txt", "poly.txt", "syl.txt", "symbols.txt")

    @Volatile
    private var cached: File? = null

    fun ensure(filesDir: File, assets: AssetManager): File {
        val dir = File(filesDir, "tts")
        cached?.let { if (dir == it && File(it, "symbols.txt").exists()) return it }
        if (!dir.exists()) dir.mkdirs()
        for (n in FILES) {
            val out = File(dir, n)
            if (out.exists() && out.length() > 0) continue
            assets.open("tts/$n").use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
        }
        cached = dir
        return dir
    }
}

object TtsVoices {

    fun voicesRoot(context: Context): File {
        val dir = File(context.filesDir, "voices")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** 只接受真正可读的完整声音包（共享目录里的包对我们是不可读的，要过滤掉）。 */
    private fun isUsable(dir: File): Boolean = VoicePackValidator.errors(dir).isEmpty()

    // Preserve older voice packs only when the system already grants read access.
    // Never request broad storage access, and never delete from either shared root.
    fun roots(context: Context): List<File> = buildList {
        add(voicesRoot(context))
        val shared = context.primarySharedRoot()
        if (shared != null) {
            add(File(shared, "Android/media/com.moe.gsvtts/voices"))
            add(File(shared, "LocalKB/voices"))
        }
    }

    fun list(context: Context): List<TtsVoice> = list(roots(context))

    internal fun list(roots: List<File>): List<TtsVoice> {
        val out = ArrayList<TtsVoice>()
        for (root in roots) {
            val dirs = runCatching { root.listFiles { f -> f.isDirectory } }.getOrNull() ?: continue
            for (d in dirs) {
                if (!isUsable(d)) continue
                val name = runCatching {
                    File(d, "meta.properties").readLines()
                        .firstOrNull { it.startsWith("name=") }?.substringAfter("=")?.trim()
                }.getOrNull()?.takeIf { it.isNotEmpty() } ?: d.name
                if (out.none { it.dir.absolutePath == d.absolutePath }) {
                    out.add(TtsVoice(d.name, name, d, owned = root == roots.first()))
                }
            }
        }
        return out.sortedBy { it.name }
    }

    /** 从 zip 导入一个声音包（压缩包内任意层级含 meta.properties 即可）。 */
    fun importZip(context: Context, uri: Uri, onProgress: (String) -> Unit = {}): Result<TtsVoice> = runCatching {
        val root = voicesRoot(context)
        val tmp = java.nio.file.Files.createTempDirectory(context.noBackupFilesDir.toPath(), "voice-import-").toFile()
        try {
            var total = 0L
            var checkedUntil = 0L
            var count = 0
            val seen = HashSet<String>()
            val buffer = ByteArray(65536)
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "无法打开文件" }
                ZipInputStream(input.buffered()).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        require(++count <= 10000) { "声音包文件数量过多" }
                        val destination = File(tmp, entry.name).canonicalFile
                        require(destination.toPath().startsWith(tmp.canonicalFile.toPath()) && destination != tmp.canonicalFile) { "声音包含不安全路径" }
                        require(seen.add(destination.path)) { "声音包含重复文件" }
                        if (entry.isDirectory) destination.mkdirs() else {
                            destination.parentFile?.mkdirs()
                            destination.outputStream().use { out ->
                                while (true) {
                                    val n = zip.read(buffer)
                                    if (n < 0) break
                                    total += n
                                    require(total <= 8L * 1024 * 1024 * 1024) { "声音包解压后超过 8 GiB" }
                                    if (total > checkedUntil) {
                                        StorageBudget.requireBytes(context, tmp, n + 4 * StorageBudget.MIB, 32 * StorageBudget.MIB)
                                        checkedUntil = total + 4 * StorageBudget.MIB
                                    }
                                    out.write(buffer, 0, n)
                                }
                            }
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            }
            val candidates = tmp.walkTopDown().filter { it.isFile && it.name == "meta.properties" }.toList()
            require(candidates.size == 1) { "声音包必须包含且只包含一个 meta.properties" }
            val source = candidates.single().parentFile!!
            val errors = VoicePackValidator.errors(source)
            require(errors.isEmpty()) { errors.joinToString("；") }
            val meta = java.util.Properties().apply { File(source, "meta.properties").reader(Charsets.UTF_8).use { load(it) } }
            val name = meta.getProperty("name")?.takeIf { it.isNotBlank() } ?: source.name
            val dest = File(root, "voice_" + java.util.UUID.randomUUID().toString())
            require(source.renameTo(dest)) { "声音包安装失败" }
            onProgress("导入完成：$name")
            TtsVoice(dest.name, name, dest)
        } finally { tmp.deleteRecursively() }
    }

    internal fun delete(voice: TtsVoice, appRoot: File): Boolean = runCatching {
        voice.owned && voice.dir.canonicalFile.parentFile == appRoot.canonicalFile &&
            !java.nio.file.Files.isSymbolicLink(voice.dir.toPath()) && voice.dir.deleteRecursively()
    }.getOrDefault(false)
}

/**
 * 分段流式播放器：
 * 把文本切成 ≤40 字的句子，生产者逐句合成、消费者逐句播放；
 * 合成下一句的同时播放当前句，首句合成完即可出声。
 */
class TtsPlayer(context: Context) {
    private val filesDir = context.applicationContext.filesDir
    private val assets = context.applicationContext.assets
    private val voiceRoots = TtsVoices.roots(context.applicationContext)
    private val playbackMutex = kotlinx.coroutines.sync.Mutex()
    private val generation = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var closed = false

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null

    @Volatile
    var speaking: Boolean = false
        private set

    @Volatile
    var status: String? = null
        private set

    /** 朗读开始/结束时回调（用于情境声 ducking）。 */
    @Volatile
    var onSpeakingChanged: ((Boolean) -> Unit)? = null

    private var engine: GsvEngine? = null
    private var engineDir: String? = null
    private var track: AudioTrack? = null

    /** 已合成片段缓存（重复朗读 / 回跳同一句时直接复用）。 */
    private val cache = object : LinkedHashMap<String, ShortArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ShortArray>?): Boolean = size > 64
    }

    @Synchronized
    private fun engineFor(voice: TtsVoice): GsvEngine {
        val key = voice.dir.absolutePath
        engine?.let { if (engineDir == key && it.loaded) return it }
        engine?.close()
        val e = GsvEngine(voice.dir, TtsAssets.ensure(filesDir, assets))
        e.load()
        if (!e.loaded) error("引擎加载失败：${voice.name}")
        engine = e
        engineDir = key
        return e
    }

    @Synchronized
    fun speak(text: String, voice: TtsVoice?, speed: Int = 100) {
        val clean = text.trim()
        if (clean.isEmpty() || closed) return
        stop()
        val request = generation.get()
        // P2-8：在启动协程前同步置位，避免快速连点重复进入
        speaking = true
        onSpeakingChanged?.invoke(true)

        job = scope.launch {
            playbackMutex.withLock {
            kotlinx.coroutines.coroutineScope {
            if (request != generation.get()) return@coroutineScope
            try {
                val v = voice ?: TtsVoices.list(voiceRoots).firstOrNull() ?: run {
                    status = "没有可用的声音包"
                    return@coroutineScope
                }
                val sentences = split(clean)
                if (sentences.isEmpty()) return@coroutineScope

                status = "加载音色 ${v.name}…"
                val e = engineFor(v)

                val ch = Channel<ShortArray>(2)
                val producer = launch(Dispatchers.Default) {
                    try {
                        for ((idx, s) in sentences.withIndex()) {
                            val key = "${v.dir.name}|$speed|$s"
                            val pcm = synchronized(cache) { cache[key] }
                                ?: e.synthesize(s, speed.coerceIn(50, 200))
                            if (pcm.isNotEmpty()) {
                                synchronized(cache) { cache[key] = pcm }
                                if (request == generation.get()) status = "合成 ${idx + 1}/${sentences.size}…"
                                ch.send(pcm)
                            }
                        }
                    } finally {
                        ch.close()
                    }
                }

                var played = 0
                for (pcm in ch) {
                    if (!speaking || request != generation.get()) break
                    status = "播放中 ${played + 1}/${sentences.size}"
                    play(pcm, request)
                    played++
                }
                producer.cancel()
                if (request == generation.get()) status = if (played > 0) null else "没有合成出音频"
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (t: Exception) {
                if (request == generation.get()) status = "朗读失败：${t.message}"
            } finally {
                if (request == generation.get()) {
                    speaking = false
                    onSpeakingChanged?.invoke(false)
                }
            }
            }
            }
        }
    }

    /** 切句：优先句末标点，单句 ≤40 字；超长再按逗号切。 */
    private fun split(text: String): List<String> {
        val out = ArrayList<String>()
        val buf = StringBuilder()
        val ends = "。！？；!?;\n…"
        val commas = "，,、：:"

        fun flush(limit: Int) {
            var s = buf.toString().trim()
            buf.setLength(0)
            if (s.isEmpty()) return
            while (s.length > limit) {
                var cut = -1
                for (i in limit - 1 downTo limit / 2) {
                    if (commas.indexOf(s[i]) >= 0) { cut = i; break }
                }
                if (cut < 0) cut = limit - 1
                out.add(s.substring(0, cut + 1).trim())
                s = s.substring(cut + 1).trim()
            }
            if (s.isNotEmpty()) out.add(s)
        }

        for (c in text) {
            buf.append(c)
            if (ends.indexOf(c) >= 0) {
                flush(40)
            } else if (buf.length >= 40) {
                flush(40)
            }
        }
        flush(40)
        return out.filter { it.isNotBlank() }
    }

    private fun play(pcm: ShortArray, request: Long) {
        val bytes = pcm.size * 2
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(GsvEngine.SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(bytes)
            .build()
        try {
        if (request != generation.get()) return
        track = t
        t.write(pcm, 0, pcm.size)
        t.play()
        val ms = (pcm.size.toLong() * 1000 / GsvEngine.SAMPLE_RATE).toInt()
        val end = System.currentTimeMillis() + ms
        while (speaking && request == generation.get() && System.currentTimeMillis() < end) {
            Thread.sleep(20)
        }
        } finally {
        runCatching { t.stop() }
        runCatching { t.release() }
        if (track === t) track = null
        }
    }

    @Synchronized
    fun stop() {
        generation.incrementAndGet()
        speaking = false
        onSpeakingChanged?.invoke(false)
        job?.cancel()
        job = null
        track?.let {
            runCatching { it.pause() }
            runCatching { it.flush() }
        }
        track = null
        status = null
    }

    suspend fun resetForRestore() {
        stop()
        playbackMutex.withLock {
            engine?.close()
            engine = null
            engineDir = null
            synchronized(cache) { cache.clear() }
        }
    }

    suspend fun deleteVoice(voice: TtsVoice): Boolean {
        stop()
        return playbackMutex.withLock {
            if (engineDir == voice.dir.absolutePath) { engine?.close(); engine = null; engineDir = null }
            synchronized(cache) { cache.clear() }
            TtsVoices.delete(voice, voiceRoots.first())
        }
    }

    fun close() {
        closed = true
        stop()
        scope.launch {
            playbackMutex.withLock { engine?.close(); engine = null; engineDir = null }
            scope.cancel()
        }
    }
}
