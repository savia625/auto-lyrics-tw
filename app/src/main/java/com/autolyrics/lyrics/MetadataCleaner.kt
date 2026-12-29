package com.autolyrics.lyrics

import com.autolyrics.model.TrackInfo

object MetadataCleaner {

    private val QUALITY_PATTERN = Regex(
        """\b(lossless|hi-?res|hires|flac|hi-?fi|hifi|dolby\s*atmos|spatial\s*audio|atmos|mqa|hq|hd|4k|1080p|720p)\b""",
        RegexOption.IGNORE_CASE
    )
    private val BITRATE_PATTERN = Regex("""\b\d{2,3}\s*kbps\b""", RegexOption.IGNORE_CASE)
    private val BIT_DEPTH_PATTERN = Regex("""\b\d{2}-?bit\b""", RegexOption.IGNORE_CASE)
    private val SAMPLE_RATE_PATTERN = Regex("""\b\d{2,3}(\.\d)?\s*khz\b""", RegexOption.IGNORE_CASE)
    private val MULTI_SPACE = Regex("""\s{2,}""")

    // Noise tags inside half-width or full-width brackets
    // Use \b around ASCII keywords so words like "Forever", "Driver", "Alive" are not stripped
    private val BRACKET_NOISE_PATTERN = Regex(
        """\s*[\(\[（【《][^()\[\]（）【】《》]*?(?:\b(?:official|music\s*video|lyric\s*video|lyrics?|audio|visualizer|live|acoustic|m/?v|p/?v|hd|4k|hq|karaoke|instrumental|remaster(?:ed)?|version|edit)\b|\bver(?:\.|\b)|完整版|動態歌詞|歌词|歌詞|純享|纯享|官方|高音質|高音质|無損|无损|字幕|伴奏|剪輯版?|現場版?|现场版?|翻唱|電影版?|电影版?|主題曲|主题曲|片頭曲|片头曲|片尾曲|插曲|電視劇|电视剧|動漫|动漫|原聲帶?|原声带?)[^()\[\]（）【】《》]*?[\)\]）】》]""",
        RegexOption.IGNORE_CASE
    )

    // Trailing noise after pipe or dash (common on YouTube Music)
    private val TRAILING_NOISE_PATTERN = Regex(
        """\s*[\|｜\-–—]\s*(?:\b(?:official(?:\s+music)?\s*(?:video|mv|audio|visualizer)?|m/?v|lyrics?(?:\s+video)?|hd|4k)\b|動態歌詞|官方(?:完整版|歌詞|版|MV)?|完整版|純享版?|高音質|歌詞版?|字幕版?).*$""",
        RegexOption.IGNORE_CASE
    )

    // Trailing feat./ft. credits in title (word boundary prevents matching "Soft", "Gift", etc.)
    private val FEAT_PATTERN = Regex(
        """\s*[\(\[（]?\b(?:feat|ft|featuring)(?:\.|\b)\s+[^()\[\]（）]+[\)\]）]?""",
        RegexOption.IGNORE_CASE
    )

    // YouTube Music "- Topic" or "Official Channel" suffix on artist
    private val ARTIST_SUFFIX_PATTERN = Regex(
        """\s*(?:-\s*topic|\bofficial\s*(?:channel|artist|music)?|\bvevo)$""",
        RegexOption.IGNORE_CASE
    )

    // Multi-artist separators (keeps "&" intact for band names; word boundary prevents splitting "Daft Punk")
    private val ARTIST_SPLIT_PATTERN = Regex(
        """\s*(?:[•·|、/,]|\b(?:feat|ft|featuring)(?:\.|\b))\s*""",
        RegexOption.IGNORE_CASE
    )

    data class QueryVariant(
        val title: String,
        val artist: String
    )

    fun cleanArtist(raw: String): String {
        val normalized = raw.replace('\u3000', ' ').trim()
        val primary = normalized.split(ARTIST_SPLIT_PATTERN).firstOrNull().orEmpty().trim()
        val noDash = primary.split(Regex("""\s+[-–—]\s+""")).firstOrNull().orEmpty().trim()
        val noSuffix = noDash.replace(ARTIST_SUFFIX_PATTERN, "").trim()
        val cleaned = removeQualityTags(noSuffix)
        return cleaned.ifBlank { primary.ifBlank { normalized } }
    }

    fun cleanTitle(raw: String): String {
        var s = raw.replace('\u3000', ' ').trim()
        s = s.replace(BRACKET_NOISE_PATTERN, "")
        s = s.replace(TRAILING_NOISE_PATTERN, "")
        s = s.replace(FEAT_PATTERN, "")
        s = removeQualityTags(s)
        // Strip empty leftover brackets
        s = s.replace(Regex("""\s*[\(\[（【]\s*[\)\]）】]"""), "")
        return s.trim().ifBlank { raw.replace('\u3000', ' ').trim() }
    }

    fun cleanAlbum(raw: String): String {
        var s = raw.replace('\u3000', ' ').trim()
        s = removeQualityTags(s)
        s = s.replace(
            Regex("""\s*[\(\[（【].*?\b(deluxe|remaster|expanded|bonus|anniversary|edition|explicit)\b.*?[\)\]）】]""", RegexOption.IGNORE_CASE),
            ""
        )
        return s.trim().ifBlank { raw.replace('\u3000', ' ').trim() }
    }

    fun buildQueryVariants(track: TrackInfo, includeTitleOnly: Boolean = false): List<QueryVariant> {
        val variants = LinkedHashSet<QueryVariant>()
        val title = track.title.trim()
        val artist = track.artist.trim()
        if (title.isBlank()) return emptyList()

        variants.add(QueryVariant(title, artist))

        val hasCjk = ChineseConverter.containsCjk(title) || ChineseConverter.containsCjk(artist)
        if (hasCjk) {
            val sTitle = ChineseConverter.toSimplified(title)
            val sArtist = ChineseConverter.toSimplified(artist)
            if (sTitle != title || sArtist != artist) {
                variants.add(QueryVariant(sTitle, sArtist))
            }
            val tTitle = ChineseConverter.toTraditional(title)
            val tArtist = ChineseConverter.toTraditional(artist)
            if (tTitle != title || tArtist != artist) {
                variants.add(QueryVariant(tTitle, tArtist))
            }
        }

        // Also try stripping any remaining parenthetical subtitle (e.g. "(電視劇xxx主題曲)" missed by keywords)
        val bareTitle = title.replace(Regex("""\s*[\(\[（【][^()\[\]（）【】]+[\)\]）】]\s*$"""), "").trim()
        if (bareTitle.isNotBlank() && bareTitle != title) {
            variants.add(QueryVariant(bareTitle, artist))
            if (hasCjk) {
                variants.add(
                    QueryVariant(
                        ChineseConverter.toSimplified(bareTitle),
                        ChineseConverter.toSimplified(artist)
                    )
                )
            }
        }

        if (includeTitleOnly && artist.isNotBlank()) {
            variants.add(QueryVariant(title, ""))
            if (hasCjk) {
                variants.add(QueryVariant(ChineseConverter.toSimplified(title), ""))
            }
            if (bareTitle.isNotBlank() && bareTitle != title) {
                variants.add(QueryVariant(bareTitle, ""))
            }
        }

        return variants.toList()
    }

    private fun removeQualityTags(s: String): String {
        return s
            .replace(QUALITY_PATTERN, "")
            .replace(BITRATE_PATTERN, "")
            .replace(BIT_DEPTH_PATTERN, "")
            .replace(SAMPLE_RATE_PATTERN, "")
            .replace(MULTI_SPACE, " ")
            .trim()
            .trimEnd('-', '–', '—', ',', ';', ':', '•', '·', '(', '[', '（', '【', '|', '｜')
            .trimStart('-', '–', '—', ',', ';', ':', '•', '·', ')', ']', '）', '】', '|', '｜')
            .trim()
    }
}
