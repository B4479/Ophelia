package io.dsh.localkb

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

/** 解码 RTF 的 ANSI 字节、Unicode 控制词和分组状态。 */
object RtfText {
    private data class State(var skip: Boolean = false, var uc: Int = 1, var codepage: Int = 1252)
    fun decode(bytes: ByteArray): String {
        val source = bytes.toString(Charsets.ISO_8859_1)
        require(source.trimStart().startsWith("{\\rtf")) { "不是有效 RTF" }
        val out = StringBuilder()
        val pending = ByteArrayOutputStream()
        val stack = ArrayDeque<State>()
        var state = State()
        var fallback = 0
        fun flush() {
            if (!state.skip && pending.size() > 0) {
                val charset = if (state.codepage == 65001) Charsets.UTF_8
                    else Charset.forName(if (state.codepage == 936) "GBK" else "windows-" + state.codepage)
                out.append(pending.toByteArray().toString(charset))
            }
            pending.reset()
        }
        fun literal(value: Int) {
            if (fallback > 0) fallback-- else if (!state.skip) pending.write(value)
        }
        var i = 0
        while (i < source.length) {
            when (val c = source[i++]) {
                '{' -> { flush(); stack.addLast(state.copy()) }
                '}' -> { flush(); if (stack.isNotEmpty()) state = stack.removeLast() }
                '\r', '\n' -> Unit
                '\\' -> {
                    if (i >= source.length) break
                    val next = source[i++]
                    when {
                        next == '\'' -> {
                            require(i + 2 <= source.length) { "RTF 十六进制字符不完整" }
                            literal(source.substring(i, i + 2).toInt(16)); i += 2
                        }
                        next == '\\' || next == '{' || next == '}' -> literal(next.code)
                        next == '*' -> { flush(); state.skip = true }
                        next == '~' -> literal(32)
                        next == '-' || next == '_' -> literal('-'.code)
                        next.isLetter() -> {
                            flush()
                            val start = i - 1
                            while (i < source.length && source[i].isLetter()) i++
                            val word = source.substring(start, i)
                            val numberStart = i
                            if (i < source.length && source[i] == '-') i++
                            while (i < source.length && source[i].isDigit()) i++
                            val number = source.substring(numberStart, i).toIntOrNull()
                            if (i < source.length && source[i] == ' ') i++
                            when (word) {
                                "ansicpg" -> state.codepage = number ?: 1252
                                "uc" -> state.uc = (number ?: 1).coerceIn(0, 16)
                                "u" -> {
                                    if (!state.skip && number != null) out.append((number and 0xffff).toChar())
                                    fallback = state.uc
                                }
                                "par", "line" -> if (!state.skip) out.append('\n')
                                "tab" -> if (!state.skip) out.append('\t')
                                "bin" -> i = (i + (number ?: 0).coerceAtLeast(0)).coerceAtMost(source.length)
                                "fonttbl", "colortbl", "stylesheet", "info", "pict", "object", "header", "footer" -> state.skip = true
                            }
                        }
                        else -> Unit
                    }
                }
                else -> literal(c.code)
            }
        }
        flush()
        return out.toString()
    }
}
