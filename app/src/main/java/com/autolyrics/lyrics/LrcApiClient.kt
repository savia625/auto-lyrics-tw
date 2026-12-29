package com.autolyrics.lyrics

import com.autolyrics.model.TrackInfo
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

object LrcApiClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private const val USER_AGENT = "AutoLyrics v1.10 (https://github.com/GitUpGitUp/auto-lyrics)"

    data class LrcApiResult(
        val lyrics: String,
        val isSynced: Boolean
    )

    fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isBlank()) return ""
        val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
        return withScheme.removeSuffix("/lyrics")
    }

    fun getLyrics(baseUrlRaw: String, track: TrackInfo): LrcApiResult? {
        val baseUrl = normalizeBaseUrl(baseUrlRaw)
        if (baseUrl.isBlank()) return null

        val variants = MetadataCleaner.buildQueryVariants(track, includeTitleOnly = false)
        var plainFallback: String? = null

        for (v in variants.take(2)) {
            val lrc = fetch(baseUrl, v.title, v.artist, track.album) ?: continue
            if (!LyricsMatcher.isMeaningfulLyrics(lrc)) continue
            if (LyricsMatcher.hasSyncedTimestamps(lrc)) {
                return LrcApiResult(lrc, isSynced = true)
            } else if (plainFallback == null) {
                plainFallback = lrc
            }
        }

        return plainFallback?.let { LrcApiResult(it, isSynced = false) }
    }

    private fun fetch(baseUrl: String, title: String, artist: String, album: String): String? {
        val parsed = "$baseUrl/lyrics".toHttpUrlOrNull() ?: return null
        val urlBuilder = parsed.newBuilder()
            .addQueryParameter("title", title)
        if (artist.isNotBlank()) {
            urlBuilder.addQueryParameter("artist", artist)
        }
        if (album.isNotBlank()) {
            urlBuilder.addQueryParameter("album", album)
        }

        val request = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", USER_AGENT)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body?.string()?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }
}
