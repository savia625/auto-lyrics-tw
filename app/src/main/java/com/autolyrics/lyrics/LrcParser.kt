package com.autolyrics.lyrics

import com.autolyrics.model.LyricLine
import com.autolyrics.model.LyricWord

object LrcParser {

    private val LINE_TIMESTAMP = Regex("""\[(\d{1,3}):(\d{2})[.:](\d{1,3})]""")
    private val WORD_TIMESTAMP = Regex("""<(\d{1,3}):(\d{2})[.:](\d{1,3})>""")

    fun parse(lrc: String): List<LyricLine> {
        return lrc.lines()
            .flatMap { line -> parseLine(line) }
            .sortedBy { it.timeMs }
    }

    fun parseKaraoke(lrc: String): List<LyricLine> {
        return lrc.lines()
            .flatMap { line -> parseKaraokeLine(line) }
            .sortedBy { it.timeMs }
    }

    fun joinWords(words: List<LyricWord>): String {
        if (words.isEmpty()) return ""
        val sb = StringBuilder()
        for (i in words.indices) {
            val current = words[i].text
            sb.append(current)
            if (i < words.size - 1) {
                val next = words[i + 1].text
                if (needsSpaceBetween(current, next)) {
                    sb.append(' ')
                }
            }
        }
        return sb.toString().trim()
    }

    private fun needsSpaceBetween(prev: String, next: String): Boolean {
        val lastChar = prev.lastOrNull() ?: return false
        val firstChar = next.firstOrNull() ?: return false
        return !(ChineseConverter.isCjkChar(lastChar) && ChineseConverter.isCjkChar(firstChar))
    }

    private fun parseLine(line: String): List<LyricLine> {
        val timestamps = mutableListOf<Long>()
        var remaining = line.trim().trimStart('\uFEFF')

        while (remaining.startsWith("[")) {
            val match = LINE_TIMESTAMP.find(remaining) ?: break
            if (match.range.first != 0) break
            timestamps.add(parseTimestamp(match))
            remaining = remaining.substring(match.range.last + 1)
        }

        if (timestamps.isEmpty()) return emptyList()

        val text = remaining.trim()
        return timestamps.map { ts ->
            LyricLine(ts, text.ifBlank { "♪" })
        }
    }

    private fun parseKaraokeLine(line: String): List<LyricLine> {
        val timestamps = mutableListOf<Long>()
        var remaining = line.trim().trimStart('\uFEFF')

        while (remaining.startsWith("[")) {
            val match = LINE_TIMESTAMP.find(remaining) ?: break
            if (match.range.first != 0) break
            timestamps.add(parseTimestamp(match))
            remaining = remaining.substring(match.range.last + 1)
        }

        if (timestamps.isEmpty()) return emptyList()

        val words = parseWords(remaining)
        val fullText = joinWords(words)

        return timestamps.map { ts ->
            if (words.isNotEmpty() && fullText.isNotBlank()) {
                LyricLine(ts, fullText, words)
            } else {
                LyricLine(ts, fullText.ifBlank { "♪" })
            }
        }
    }

    private fun parseWords(text: String): List<LyricWord> {
        val words = mutableListOf<LyricWord>()
        var remaining = text

        while (remaining.isNotEmpty()) {
            val match = WORD_TIMESTAMP.find(remaining)
            if (match == null) {
                val leftover = remaining.trim()
                if (leftover.isNotBlank() && words.isNotEmpty()) {
                    val last = words.removeAt(words.lastIndex)
                    val sep = if (needsSpaceBetween(last.text, leftover)) " " else ""
                    words.add(LyricWord(last.timeMs, (last.text + sep + leftover).trim()))
                }
                break
            }

            val beforeTag = remaining.substring(0, match.range.first).trim()
            if (beforeTag.isNotBlank() && words.isNotEmpty()) {
                val last = words.removeAt(words.lastIndex)
                val sep = if (needsSpaceBetween(last.text, beforeTag)) " " else ""
                words.add(LyricWord(last.timeMs, (last.text + sep + beforeTag).trim()))
            }

            val timeMs = parseTimestamp(match)
            remaining = remaining.substring(match.range.last + 1)

            val nextMatch = WORD_TIMESTAMP.find(remaining)
            val wordText = if (nextMatch != null) {
                remaining.substring(0, nextMatch.range.first).trim()
            } else {
                remaining.trim().also { remaining = "" }
            }
            if (nextMatch != null) {
                remaining = remaining.substring(nextMatch.range.first)
            }

            if (wordText.isNotBlank()) {
                words.add(LyricWord(timeMs, wordText))
            } else {
                words.add(LyricWord(timeMs, ""))
            }
        }

        return words.filter { it.text.isNotBlank() }
    }

    private fun parseTimestamp(match: MatchResult): Long {
        val min = match.groupValues[1].toLong()
        val sec = match.groupValues[2].toLong()
        val msRaw = match.groupValues[3]
        val ms = when (msRaw.length) {
            1 -> msRaw.toLong() * 100
            2 -> msRaw.toLong() * 10
            else -> msRaw.toLong()
        }
        return min * 60_000 + sec * 1_000 + ms
    }
}
