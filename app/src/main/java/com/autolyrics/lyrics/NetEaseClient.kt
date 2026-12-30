package com.autolyrics.lyrics

import com.autolyrics.model.TrackInfo
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

object NetEaseClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()
    private const val SEARCH_URL = "https://music.163.com/api/search/get/web"
    private const val LYRIC_URL = "https://music.163.com/api/song/lyric"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    data class SearchResponse(
        @SerializedName("code") val code: Int?,
        @SerializedName("result") val result: SearchResult?
    )

    data class SearchResult(
        @SerializedName("songs") val songs: List<SongItem>?
    )

    data class SongItem(
        @SerializedName("id") val id: Long?,
        @SerializedName("name") val name: String?,
        @SerializedName("duration") val duration: Long?,
        @SerializedName("artists") val artists: List<ArtistItem>?
    )

    data class ArtistItem(
        @SerializedName("name") val name: String?
    )

    data class LyricResponse(
        @SerializedName("code") val code: Int?,
        @SerializedName("lrc") val lrc: LyricBody?
    )

    data class LyricBody(
        @SerializedName("lyric") val lyric: String?
    )

    data class NetEaseResult(
        val lyrics: String,
        val isSynced: Boolean
    )

    fun getLyrics(track: TrackInfo): NetEaseResult? {
        val durationSec = if (track.durationMs > 0) (track.durationMs / 1000).toInt() else 0
        val variants = MetadataCleaner.buildQueryVariants(track, includeTitleOnly = false)
        val scoredCandidates = LinkedHashMap<Long, Double>()

        for (v in variants.take(3)) {
            val query = if (v.artist.isNotBlank()) "${v.title} ${v.artist}" else v.title
            val songs = searchSongs(query)
            for (song in songs) {
                val id = song.id ?: continue
                val artistJoined = song.artists?.mapNotNull { it.name }?.joinToString(" ").orEmpty()
                val candDurationSec = ((song.duration ?: 0L) / 1000L).toInt()
                val score = LyricsMatcher.score(
                    targetTitle = track.title,
                    targetArtist = track.artist,
                    targetDurationSec = durationSec,
                    candidate = LyricsMatcher.MatchCandidate(
                        title = song.name.orEmpty(),
                        artist = artistJoined,
                        durationSec = candDurationSec,
                        hasSynced = false
                    )
                )
                if (score >= LyricsMatcher.MIN_ACCEPTABLE_SCORE) {
                    val prev = scoredCandidates[id]
                    if (prev == null || score > prev) {
                        scoredCandidates[id] = score
                    }
                }
            }
            if (scoredCandidates.values.any { it >= 100.0 }) break
        }

        val topIds = scoredCandidates.entries
            .sortedByDescending { it.value }
            .take(4)
            .map { it.key }

        var plainFallback: String? = null
        for (songId in topIds) {
            val lrc = fetchLyricById(songId) ?: continue
            if (!LyricsMatcher.isMeaningfulLyrics(lrc)) continue
            if (LyricsMatcher.hasSyncedTimestamps(lrc)) {
                return NetEaseResult(lrc, isSynced = true)
            } else if (plainFallback == null) {
                plainFallback = lrc
            }
        }

        return plainFallback?.let { NetEaseResult(it, isSynced = false) }
    }

    private fun searchSongs(query: String): List<SongItem> {
        val url = SEARCH_URL.toHttpUrl().newBuilder()
            .addQueryParameter("csrf_token", "")
            .addQueryParameter("s", query)
            .addQueryParameter("type", "1")
            .addQueryParameter("offset", "0")
            .addQueryParameter("total", "true")
            .addQueryParameter("limit", "12")
            .build()

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://music.163.com/")
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val body = response.body?.string() ?: return emptyList()
                val parsed = gson.fromJson(body, SearchResponse::class.java)
                parsed?.result?.songs ?: emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fetchLyricById(songId: Long): String? {
        val url = LYRIC_URL.toHttpUrl().newBuilder()
            .addQueryParameter("id", songId.toString())
            .addQueryParameter("lv", "1")
            .addQueryParameter("kv", "1")
            .addQueryParameter("tv", "-1")
            .build()

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://music.163.com/")
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                val parsed = gson.fromJson(body, LyricResponse::class.java)
                parsed?.lrc?.lyric?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }
}
