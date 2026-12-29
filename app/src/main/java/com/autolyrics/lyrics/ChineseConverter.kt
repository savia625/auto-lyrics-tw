package com.autolyrics.lyrics

import com.autolyrics.model.LyricLine
import com.autolyrics.model.LyricWord
import com.github.houbb.opencc4j.util.ZhConverterUtil

object ChineseConverter {

    private val CJK_REGEX = Regex("""[\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF]""")

    @Volatile
    private var warmedUp = false

    fun warmUp() {
        if (warmedUp) return
        try {
            ZhConverterUtil.toTraditional("简体")
            ZhConverterUtil.toSimple("繁體")
            warmedUp = true
        } catch (_: Throwable) {
            // Keep app running even if dictionary fails to load on a device
        }
    }

    fun containsCjk(text: String): Boolean {
        return CJK_REGEX.containsMatchIn(text)
    }

    fun isCjkChar(c: Char): Boolean {
        val code = c.code
        return code in 0x3400..0x4DBF ||
            code in 0x4E00..0x9FFF ||
            code in 0xF900..0xFAFF
    }

    fun toTraditional(text: String): String {
        if (text.isBlank() || !containsCjk(text)) return text
        return try {
            ZhConverterUtil.toTraditional(text)
        } catch (_: Throwable) {
            text
        }
    }

    fun toSimplified(text: String): String {
        if (text.isBlank() || !containsCjk(text)) return text
        return try {
            ZhConverterUtil.toSimple(text)
        } catch (_: Throwable) {
            text
        }
    }

    fun convertLinesToTraditional(lines: List<LyricLine>): List<LyricLine> {
        return lines.map { line ->
            val convertedText = toTraditional(line.text)
            val convertedWords = if (line.words.isEmpty()) {
                line.words
            } else {
                line.words.map { w -> LyricWord(w.timeMs, toTraditional(w.text)) }
            }
            if (convertedText == line.text && convertedWords == line.words) {
                line
            } else {
                LyricLine(line.timeMs, convertedText, convertedWords)
            }
        }
    }
}
