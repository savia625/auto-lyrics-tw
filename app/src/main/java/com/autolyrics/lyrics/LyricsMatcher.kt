package com.autolyrics.lyrics

import kotlin.math.abs

object LyricsMatcher {

    const val MIN_ACCEPTABLE_SCORE = 62.0
    private val PUNCT_AND_SPACE = Regex("""[\s\p{P}\p{S}]+""")
    private val ARTIST_TOKEN_SPLIT = Regex("""[\s•·|、/,;&+]+""")
    private val VERSION_NOISE_WORDS = listOf(
        "翻唱", "伴奏", "纯音乐", "纯享", "现场", "演唱版",
        "cover", "instrumental", "karaoke", "remix", "dj", "live"
    )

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
        val lengthRatio = minOf(tTitle.length, cTitle.length).toDouble() /
            maxOf(tTitle.length, cTitle.length).toDouble()
        val isContained = (cTitle.contains(tTitle) || tTitle.contains(cTitle)) && lengthRatio >= 0.55

        // Guard against obviously wrong titles (and short titles matching unrelated long titles)
        if (titleSim < 0.55 && !isContained) {
            return -1.0
        }

        val titleScore = when {
            tTitle == cTitle -> 50.0
            isContained -> 36.0 + titleSim * 10.0
            else -> titleSim * 44.0
        }

        val tArtistRaw = targetArtist.trim()
        val cArtistRaw = candidate.artist.trim()
        val tArtist = normalizeForMatch(tArtistRaw)
        val cArtist = normalizeForMatch(cArtistRaw)

        val artistScore: Double
        val crossScriptArtist: Boolean
        if (tArtist.isEmpty()) {
            artistScore = 10.0
            crossScriptArtist = false
        } else if (cArtist.isEmpty()) {
            // Candidate missing artist name: require strict title + duration below
            artistScore = 0.0
            crossScriptArtist = false
        } else {
            val tHasCjk = ChineseConverter.containsCjk(tArtist)
            val cHasCjk = ChineseConverter.containsCjk(cArtist)
            crossScriptArtist = (tHasCjk != cHasCjk)

            val tokenMatched = hasSharedArtistToken(tArtistRaw, cArtistRaw)
            val artistSim = similarity(tArtist, cArtist)

            if (tArtist == cArtist) {
                artistScore = 35.0
            } else if (cArtist.contains(tArtist) || tArtist.contains(cArtist) || tokenMatched) {
                artistScore = 28.0
            } else if (!crossScriptArtist && artistSim < 0.45) {
                // Same script (e.g. both Chinese or both English) and completely different singer -> REJECT!
                return -1.0
            } else if (crossScriptArtist) {
                // E.g. "Jay Chou" vs "周杰伦" — allow ONLY with exact title + tight duration check below
                artistScore = 0.0
            } else {
                artistScore = artistSim * 28.0
            }
        }

        val durationScore = if (targetDurationSec > 0 && candidate.durationSec > 0) {
            val diff = abs(candidate.durationSec - targetDurationSec)
            if (crossScriptArtist && diff > 3) {
                return -1.0
            }
            if (cArtist.isEmpty() && tArtist.isNotEmpty() && diff > 3) {
                return -1.0
            }
            when {
                diff <= 2 -> 20.0
                diff <= 3 -> 17.0
                diff <= 5 -> 13.0
                diff <= 10 -> 7.0
                diff <= 15 -> 0.0
                else -> return -1.0 // Likely a different version / wrong song
            }
        } else {
            if (crossScriptArtist || (cArtist.isEmpty() && tArtist.isNotEmpty())) {
                return -1.0 // Cannot verify artist identity without duration when artist text doesn't match
            }
            10.0
        }

        // Cross-script or missing-artist matches must have exact normalized title
        if ((crossScriptArtist || (cArtist.isEmpty() && tArtist.isNotEmpty())) && tTitle != cTitle) {
            return -1.0
        }

        // Penalize cover / live / remix / DJ / instrumental unless target title itself asks for it
        val tTitleLower = normalizeForMatch(targetTitle)
        val cTitleLower = normalizeForMatch(candidate.title)
        val versionPenalty = if (VERSION_NOISE_WORDS.any { word ->
                val normWord = normalizeForMatch(word)
                cTitleLower.contains(normWord) && !tTitleLower.contains(normWord)
            }
        ) {
            -25.0
        } else {
            0.0
        }

        val syncedBonus = if (candidate.hasSynced) 15.0 else 0.0
        return titleScore + artistScore + durationScore + syncedBonus + versionPenalty
    }

    private fun hasSharedArtistToken(rawTarget: String, rawCandidate: String): Boolean {
        val targetTokens = splitArtistTokens(rawTarget)
        val candTokens = splitArtistTokens(rawCandidate)
        if (targetTokens.isEmpty() || candTokens.isEmpty()) return false

        return targetTokens.any { t ->
            candTokens.any { c ->
                t == c || (minOf(t.length, c.length) >= 2 && (t.contains(c) || c.contains(t)))
            }
        }
    }

    private fun splitArtistTokens(raw: String): Set<String> {
        return raw.replace('\u3000', ' ')
            .lowercase()
            .split(ARTIST_TOKEN_SPLIT)
            .map { normalizeForMatch(it) }
            .filter { it.length >= 2 || (it.length == 1 && ChineseConverter.containsCjk(it)) }
            .toSet()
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
