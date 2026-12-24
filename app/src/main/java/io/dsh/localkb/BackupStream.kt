package io.dsh.localkb

import java.io.*
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** 每个分块独立认证，避免 Android 解密大文件时在内存中缓存整个备份。 */
internal object BackupStream {
    private val magic = "OPHELIA1".toByteArray()
    private const val BLOCK = 256 * 1024
    private fun key(password: CharArray, salt: ByteArray): SecretKeySpec {
        require(password.size >= 8) { "备份密码至少需要 8 个字符" }
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        return try {
            SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally { spec.clearPassword() }
    }

    private class Frames(val secret: SecretKeySpec) {
        private var next = 0L

        // 每份备份使用新的随机盐派生独立密钥。序号保证同一密钥下 IV 唯一。
        fun process(mode: Int, bytes: ByteArray, off: Int, len: Int): ByteArray {
            val iv = ByteBuffer.allocate(12).putInt(1).putLong(next++).array()
            return Cipher.getInstance("AES/GCM/NoPadding").run {
                init(mode, secret, GCMParameterSpec(128, iv))
                updateAAD(magic)
                doFinal(bytes, off, len)
            }
        }
    }

    fun write(out: OutputStream, password: CharArray, block: (DataOutputStream) -> Unit) {
        val raw = DataOutputStream(out)
        val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val frames = Frames(key(password, salt))
        raw.write(magic)
        raw.write(salt)
        val encrypted = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                var pos = 0
                while (pos < len) {
                    val size = minOf(BLOCK, len - pos)
                    val data = frames.process(Cipher.ENCRYPT_MODE, b, off + pos, size)
                    raw.writeInt(data.size)
                    raw.write(data)
                    pos += size
                }
            }
        }
        val stream = DataOutputStream(BufferedOutputStream(encrypted, BLOCK))
        block(stream)
        stream.flush()
        // 认证的空块是唯一合法的结束标记。
        raw.writeInt(16)
        raw.write(frames.process(Cipher.ENCRYPT_MODE, byteArrayOf(), 0, 0))
        raw.flush()
    }

    fun read(input: InputStream, password: CharArray, block: (DataInputStream) -> Unit) {
        val raw = DataInputStream(input.buffered())
        require(ByteArray(magic.size).also { raw.readFully(it) }.contentEquals(magic)) { "不是受支持的 Ophelia 备份" }
        val frames = Frames(key(password, ByteArray(32).also { raw.readFully(it) }))
        val decrypted = object : InputStream() {
            var current = ByteArrayInputStream(byteArrayOf())
            var ended = false
            fun ready(): Boolean {
                if (current.available() != 0) return true
                if (ended) return false
                val len = raw.readInt()
                require(len in 16..BLOCK + 16)
                val data = ByteArray(len).also { raw.readFully(it) }
                val plain = frames.process(Cipher.DECRYPT_MODE, data, 0, len)
                ended = plain.isEmpty()
                current = ByteArrayInputStream(plain)
                return !ended
            }
            override fun read() = if (ready()) current.read() else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                if (len == 0) 0 else if (ready()) current.read(b, off, len) else -1
        }
        val stream = DataInputStream(decrypted)
        block(stream)
        require(stream.read() == -1 && decrypted.ended && raw.read() == -1) { "备份长度不符" }
    }
}
