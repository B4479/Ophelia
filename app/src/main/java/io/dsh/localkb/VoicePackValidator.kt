package io.dsh.localkb

import java.io.File
import java.util.Properties

object VoicePackValidator {
    private val models = listOf("t2s_encoder_fp32.onnx", "t2s_first_stage_decoder_fp32.onnx",
        "t2s_stage_decoder_fp32.onnx", "vits_fp32.onnx")
    fun errors(dir: File): List<String> {
        val errors = ArrayList<String>()
        val meta = Properties()
        val metaFile = File(dir, "meta.properties")
        if (!metaFile.isFile || metaFile.length() == 0L) return listOf("缺少 meta.properties")
        runCatching { metaFile.reader(Charsets.UTF_8).use { meta.load(it) } }
            .getOrElse { return listOf("meta.properties 无法读取") }
        fun required(name: String) {
            val file = File(dir, name)
            if (!file.isFile || !file.canRead() || file.length() == 0L) errors.add("缺少或为空：$name")
        }
        (models + listOf("ref/ref_seq.i64", "ref/ref_bert.f32", "ref/ssl.f32")).forEach(::required)
        val v2pp = meta.getProperty("type") == "v2pp"
        if (v2pp) listOf("ref/ge.f32", "ref/ge_adv.f32").forEach(::required)
        else required("ref/ref_audio.f32")
        fun dimension(key: String): Long = meta.getProperty(key)?.toLongOrNull()?.takeIf { it in 1..10000000 }
            ?: 0L.also { errors.add("维度无效：$key") }
        val seq = dimension("ref_seq_len")
        val bert = dimension("ref_bert_dim")
        val ssl = dimension("ssl_len")
        fun size(name: String, expected: Long) {
            if (File(dir, name).length() != expected || expected <= 0L) errors.add("尺寸不匹配：$name")
        }
        size("ref/ref_seq.i64", seq * 8)
        size("ref/ref_bert.f32", seq * bert * 4)
        size("ref/ssl.f32", ssl * 768 * 4)
        if (bert != 1024L) errors.add("当前语音引擎要求 ref_bert_dim=1024")
        if (!v2pp) size("ref/ref_audio.f32", dimension("ref_audio_len") * 4)
        return errors.distinct()
    }
}
