package com.autolyrics.lyrics

import kotlin.math.abs

object LyricsMatcher {

    const val MIN_ACCEPTABLE_SCORE = 35.0
    private val PUNCT_AND_SPACE = Regex("""[\s\p{P}\p{S}]+""")

    data class MatchCandidate(
        val title: String,
        val artist: String,
        val durationSec: Int,
        val hasSynced: Boolean
    )

    fun normalizeForMatch(raw: String): String {
        val cleaned = raw
            .replace('\u3000', ' ')
            .lowercase()
            .trim()
        val simplified = if (ChineseConverter.containsCjk(cleaned)) {
            ChineseConverter.toSimplified(cleaned)
        } else {
            cleaned
        }
        return simplified.replace(PUNCT_AND_SPACE, "")
    }

    fun score(
        targetTitle: String,
        targetArtist: String,
        targetDurationSec: Int,
        candidate: MatchCandidate
    ): Double {
        val tTitle = normalizeForMatch(targetTitle)
        val cTitle = normalizeForMatch(candidate.title)
        if (tTitle.isEmpty() || cTitle.isEmpty()) return -1.0

        val titleSim = similarity(tTitle, cTitle)
        // Guard against obviously wrong songs
        if (titleSim < 0.45 && !cTitle.contains(tTitle) && !tTitle.contains(cTitle)) {
            return -1.0
        }

        val titleScore = when {
            tTitle == cTitle -> 50.0
            cTitle.contains(tTitle) || tTitle.contains(cTitle) -> 36.0 + titleSim * 10.0
            else -> titleSim * 45.0
        }

        val tArtist = normalizeForMatch(targetArtist)
        val cArtist = normalizeForMatch(candidate.artist)
        val artistScore = when {
            tArtist.isEmpty() -> 15.0
            cArtist.isEmpty() -> 5.0
            tArtist == cArtist -> 30.0
            cArtist.contains(tArtist) || tArtist.contains(cArtist) -> 24.0
            else -> similarity(tArtist, cArtist) * 28.0
        }

        val durationScore = if (targetDurationSec > 0 && candidate.durationSec > 0) {
            val diff = abs(candidate.durationSec - targetDurationSec)
            when {
                diff <= 2 -> 20.0
                diff <= 3 -> 17.0
                diff <= 5 -> 13.0
                diff <= 10 -> 7.0
                diff <= 15 -> 0.0
                else -> return -1.0 // Likely a different version / wrong song
            }
        } else {
            10.0
        }

        val syncedBonus = if (candidate.hasSynced) 15.0 else 0.0
        return titleScore + artistScore + durationScore + syncedBonus
    }

    fun hasSyncedTimestamps(lrc: String): Boolean {
        return Regex("""\[\d{1,3}:\d{2}[.:]\d{1,3}]""").containsMatchIn(lrc)
    }

    fun isMeaningfulLyrics(raw: String): Boolean {
        val text = raw.trim()
        if (text.length < 10) return false
        if (text.startsWith("<!doctype", ignoreCase = true) ||
            text.startsWith("<html", ignoreCase = true) ||
            text.startsWith("lyrics not found", ignoreCase = true)
        ) return false

        val stripped = text.lines()
            .map { it.replace(Regex("""\[[^\]]*]"""), "").trim() }
            .filter { it.isNotBlank() }

        if (stripped.isEmpty()) return false

        val joined = stripped.joinToString("")
        val lower = joined.lowercase()
        if (lower.contains("纯音乐，请欣赏") ||
            lower.contains("純音樂，請欣賞") ||
            lower.contains("没有填词的纯音乐") ||
            lower.contains("沒有填詞的純音樂")
        ) {
            return false
        }

        return stripped.size >= 2 || joined.length >= 12
    }

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 1.0
        val dist = levenshtein(a, b)
        return (1.0 - dist.toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    curr[j - 1] + 1,
                    prev[j] + 1,
                    prev[j - 1] + cost
                )
            }
            System.arraycopy(curr, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }
}
