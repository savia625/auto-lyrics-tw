package com.autolyrics.lyrics

import android.util.Base64
import com.autolyrics.model.TrackInfo
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

object KuGouClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()
    private const val SEARCH_URL = "https://lyrics.kugou.com/search"
    private const val DOWNLOAD_URL = "https://lyrics.kugou.com/download"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    data class SearchResponse(
        @SerializedName("status") val status: Int?,
        @SerializedName("candidates") val candidates: List<Candidate>?
    )

    data class Candidate(
        @SerializedName("id") val id: String?,
        @SerializedName("accesskey") val accesskey: String?,
        @SerializedName("song") val song: String?,
        @SerializedName("singer") val singer: String?,
        @SerializedName("duration") val duration: Long?
    )

    data class DownloadResponse(
        @SerializedName("status") val status: Int?,
        @SerializedName("content") val content: String?
    )

    data class KuGouResult(
        val lyrics: String,
        val isSynced: Boolean
    )

    fun getLyrics(track: TrackInfo): KuGouResult? {
        val durationSec = if (track.durationMs > 0) (track.durationMs / 1000).toInt() else 0
        val variants = MetadataCleaner.buildQueryVariants(track, includeTitleOnly = false)
        val bestCandidates = LinkedHashMap<String, Pair<Candidate, Double>>()

        for (v in variants.take(3)) {
            val keyword = if (v.artist.isNotBlank()) "${v.artist} - ${v.title}" else v.title
            val candidates = searchCandidates(keyword, track.durationMs)
            for (cand in candidates) {
                val id = cand.id ?: continue
                val key = cand.accesskey ?: continue
                if (id.isBlank() || key.isBlank()) continue

                val candDurationSec = ((cand.duration ?: 0L) / 1000L).toInt()
                val score = LyricsMatcher.score(
                    targetTitle = track.title,
                    targetArtist = track.artist,
                    targetDurationSec = durationSec,
                    candidate = LyricsMatcher.MatchCandidate(
                        title = cand.song.orEmpty(),
                        artist = cand.singer.orEmpty(),
                        durationSec = candDurationSec,
                        hasSynced = true
                    )
                )
                if (score >= LyricsMatcher.MIN_ACCEPTABLE_SCORE) {
                    val prev = bestCandidates[id]
                    if (prev == null || score > prev.second) {
                        bestCandidates[id] = cand to score
                    }
                }
            }
            if (bestCandidates.values.any { it.second >= 110.0 }) break
        }

        val topCandidates = bestCandidates.values
            .sortedByDescending { it.second }
            .take(4)
            .map { it.first }

        var plainFallback: String? = null
        for (cand in topCandidates) {
            val lrc = downloadLyric(cand.id!!, cand.accesskey!!) ?: continue
            if (!LyricsMatcher.isMeaningfulLyrics(lrc)) continue
            if (LyricsMatcher.hasSyncedTimestamps(lrc)) {
                return KuGouResult(lrc, isSynced = true)
            } else if (plainFallback == null) {
                plainFallback = lrc
            }
        }

        return plainFallback?.let { KuGouResult(it, isSynced = false) }
    }

    private fun searchCandidates(keyword: String, durationMs: Long): List<Candidate> {
        val builder = SEARCH_URL.toHttpUrl().newBuilder()
            .addQueryParameter("ver", "1")
            .addQueryParameter("man", "yes")
            .addQueryParameter("client", "pc")
            .addQueryParameter("keyword", keyword)
            .addQueryParameter("hash", "")
        if (durationMs > 0) {
            builder.addQueryParameter("duration", durationMs.toString())
        }

        val request = Request.Builder()
            .url(builder.build())
            .header("User-Agent", USER_AGENT)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val body = response.body?.string() ?: return emptyList()
                val parsed = gson.fromJson(body, SearchResponse::class.java)
                parsed?.candidates ?: emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun downloadLyric(id: String, accessKey: String): String? {
        val url = DOWNLOAD_URL.toHttpUrl().newBuilder()
            .addQueryParameter("ver", "1")
            .addQueryParameter("client", "pc")
            .addQueryParameter("id", id)
            .addQueryParameter("accesskey", accessKey)
            .addQueryParameter("fmt", "lrc")
            .addQueryParameter("charset", "utf8")
            .build()

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                val parsed = gson.fromJson(body, DownloadResponse::class.java)
                val encoded = parsed?.content ?: return null
                if (encoded.isBlank()) return null
                val decodedBytes = Base64.decode(encoded, Base64.DEFAULT)
                String(decodedBytes, Charsets.UTF_8).trimStart('\uFEFF')
            }
        } catch (_: Exception) {
            null
        }
    }
}
