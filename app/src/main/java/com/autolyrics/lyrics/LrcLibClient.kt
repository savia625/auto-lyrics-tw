package com.autolyrics.lyrics

import com.autolyrics.model.TrackInfo
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

object LrcLibClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()
    private const val BASE_URL = "https://lrclib.net/api"
    private const val USER_AGENT = "AutoLyrics v1.10.2 (https://github.com/savia625/auto-lyrics-tw)"

    data class LrcLibResponse(
        @SerializedName("id") val id: Int?,
        @SerializedName("trackName") val trackName: String?,
        @SerializedName("artistName") val artistName: String?,
        @SerializedName("albumName") val albumName: String?,
        @SerializedName("duration") val duration: Int?,
        @SerializedName("instrumental") val instrumental: Boolean?,
        @SerializedName("plainLyrics") val plainLyrics: String?,
        @SerializedName("syncedLyrics") val syncedLyrics: String?
    )

    fun getLyrics(
        trackName: String,
        artistName: String,
        albumName: String,
        durationSec: Int
    ): LrcLibResponse? {
        val target = TrackInfo(trackName, artistName, albumName, durationSec * 1000L)
        val variants = MetadataCleaner.buildQueryVariants(target, includeTitleOnly = true)

        // Priority 1: exact match with album & duration for synced lyrics (still validated!)
        if (durationSec > 0 && albumName.isNotBlank()) {
            for (v in variants.take(2)) {
                val exact = getExact(v.title, v.artist, albumName, durationSec)
                if (exact != null && isValidMatch(trackName, artistName, durationSec, exact, requireSynced = true)) {
                    return exact
                }
            }
        }

        // Priority 2: multi-variant search (original + Simplified + Traditional + title-only)
        // scored strictly by title, artist, and duration
        var bestSynced: Pair<LrcLibResponse, Double>? = null
        var bestPlain: Pair<LrcLibResponse, Double>? = null

        for (v in variants) {
            val results = searchAll(v.title, v.artist)
            for (item in results) {
                if (item.instrumental == true) continue
                val synced = item.syncedLyrics
                val plain = item.plainLyrics
                val hasSynced = !synced.isNullOrBlank() && LyricsMatcher.isMeaningfulLyrics(synced)
                val hasPlain = !plain.isNullOrBlank() && LyricsMatcher.isMeaningfulLyrics(plain)
                if (!hasSynced && !hasPlain) continue

                val candScore = LyricsMatcher.score(
                    targetTitle = trackName,
                    targetArtist = artistName,
                    targetDurationSec = durationSec,
                    candidate = LyricsMatcher.MatchCandidate(
                        title = item.trackName.orEmpty(),
                        artist = item.artistName.orEmpty(),
                        durationSec = item.duration ?: 0,
                        hasSynced = hasSynced
                    )
                )
                if (candScore < LyricsMatcher.MIN_ACCEPTABLE_SCORE) continue

                if (hasSynced) {
                    if (bestSynced == null || candScore > bestSynced!!.second) {
                        bestSynced = item to candScore
                    }
                } else if (hasPlain) {
                    if (bestPlain == null || candScore > bestPlain!!.second) {
                        bestPlain = item to candScore
                    }
                }
            }
            if (bestSynced != null && bestSynced!!.second >= 105.0) {
                return bestSynced!!.first
            }
        }

        if (bestSynced != null) return bestSynced!!.first

        // Priority 3: exact match without album for synced lyrics (strictly validated)
        if (durationSec > 0) {
            for (v in variants.take(2)) {
                val exactNoAlbum = getExact(v.title, v.artist, "", durationSec)
                if (exactNoAlbum != null && isValidMatch(trackName, artistName, durationSec, exactNoAlbum, requireSynced = true)) {
                    return exactNoAlbum
                }
            }
        }

        // Priority 4: exact match with plain lyrics (strictly validated)
        if (durationSec > 0 && albumName.isNotBlank()) {
            val exact = getExact(trackName, artistName, albumName, durationSec)
            if (exact != null && isValidMatch(trackName, artistName, durationSec, exact, requireSynced = false)) {
                return exact
            }
        }

        // Priority 5: best scored plain lyrics
        return bestPlain?.first
    }

    private fun isValidMatch(
        targetTitle: String,
        targetArtist: String,
        durationSec: Int,
        item: LrcLibResponse,
        requireSynced: Boolean
    ): Boolean {
        if (item.instrumental == true) return false
        val synced = item.syncedLyrics
        val plain = item.plainLyrics
        val hasSynced = !synced.isNullOrBlank() && LyricsMatcher.isMeaningfulLyrics(synced)
        val hasPlain = !plain.isNullOrBlank() && LyricsMatcher.isMeaningfulLyrics(plain)
        if (requireSynced && !hasSynced) return false
        if (!hasSynced && !hasPlain) return false

        val score = LyricsMatcher.score(
            targetTitle = targetTitle,
            targetArtist = targetArtist,
            targetDurationSec = durationSec,
            candidate = LyricsMatcher.MatchCandidate(
                title = item.trackName ?: targetTitle,
                artist = item.artistName ?: "",
                durationSec = item.duration ?: 0,
                hasSynced = hasSynced
            )
        )
        return score >= LyricsMatcher.MIN_ACCEPTABLE_SCORE
    }

    private fun getExact(
        trackName: String,
        artistName: String,
        albumName: String,
        durationSec: Int
    ): LrcLibResponse? {
        val urlBuilder = "$BASE_URL/get".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", trackName)
            .addQueryParameter("artist_name", artistName)
            .addQueryParameter("album_name", albumName)
            .addQueryParameter("duration", durationSec.toString())

        val request = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", USER_AGENT)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    gson.fromJson(response.body?.string(), LrcLibResponse::class.java)
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun searchAll(trackName: String, artistName: String): List<LrcLibResponse> {
        val urlBuilder = "$BASE_URL/search".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", trackName)

        if (artistName.isNotBlank()) {
            urlBuilder.addQueryParameter("artist_name", artistName)
        }

        val request = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", USER_AGENT)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val type = object : TypeToken<List<LrcLibResponse>>() {}.type
                    gson.fromJson(response.body?.string(), type) ?: emptyList()
                } else emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
