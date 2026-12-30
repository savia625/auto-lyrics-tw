package com.autolyrics.lyrics

import java.security.MessageDigest
import android.content.Context
import com.autolyrics.model.LyricLine
import com.autolyrics.model.LyricWord
import com.autolyrics.model.LyricsStatus
import com.google.gson.Gson
import java.io.File

class LyricsCache(context: Context) {

    private val cacheDir = File(context.filesDir, "lyrics_cache")
    private val gson = Gson()

    init {
        cacheDir.mkdirs()
    }

    data class CachedResult(
        val lines: List<CachedLine>,
        val status: String,
        val source: String,
        val timestamp: Long,
        val version: Int = 1
    )

    data class CachedLine(
        val timeMs: Long,
        val text: String,
        val words: List<CachedWord>
    )

    data class CachedWord(
        val timeMs: Long,
        val text: String
    )

    fun get(title: String, artist: String): Triple<List<LyricLine>, LyricsStatus, String>? {
        val file = cacheFile(title, artist)
        if (!file.exists()) return null

        return try {
            val json = file.readText()
            val cached = gson.fromJson(json, CachedResult::class.java)
            if (cached.version < CACHE_SCHEMA_VERSION) {
                file.delete()
                return null
            }
            val status = try {
                LyricsStatus.valueOf(cached.status)
            } catch (_: Exception) {
                return null
            }
            val lines = cached.lines.map { cl ->
                LyricLine(
                    timeMs = cl.timeMs,
                    text = cl.text,
                    words = cl.words.map { cw -> LyricWord(cw.timeMs, cw.text) }
                )
            }
            Triple(lines, status, cached.source)
        } catch (_: Exception) {
            file.delete()
            null
        }
    }

    fun put(title: String, artist: String, lines: List<LyricLine>, status: LyricsStatus, source: String) {
        try {
            val cached = CachedResult(
                lines = lines.map { line ->
                    CachedLine(
                        timeMs = line.timeMs,
                        text = line.text,
                        words = line.words.map { w -> CachedWord(w.timeMs, w.text) }
                    )
                },
                status = status.name,
                source = source,
                timestamp = System.currentTimeMillis(),
                version = CACHE_SCHEMA_VERSION
            )
            val file = cacheFile(title, artist)
            file.writeText(gson.toJson(cached))
        } catch (_: Exception) {
            // cache write failures are non-fatal
        }
    }

    fun getAge(title: String, artist: String): Long {
        val file = cacheFile(title, artist)
        if (!file.exists()) return Long.MAX_VALUE
        return try {
            val json = file.readText()
            val cached = gson.fromJson(json, CachedResult::class.java)
            System.currentTimeMillis() - cached.timestamp
        } catch (_: Exception) {
            Long.MAX_VALUE
        }
    }

    fun remove(title: String, artist: String) {
        try {
            cacheFile(title, artist).delete()
        } catch (_: Exception) { }
    }

    fun clearAll(): Int {
        var count = 0
        try {
            cacheDir.listFiles()?.forEach { file ->
                if (file.isFile && file.delete()) {
                    count++
                }
            }
        } catch (_: Exception) { }
        return count
    }

    private fun cacheFile(title: String, artist: String): File {
        val key = "${title.lowercase().trim()}|${artist.lowercase().trim()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hex = buildString(16) {
            for (i in 0 until 8) {
                append("%02x".format(digest[i]))
            }
        }
        return File(cacheDir, "$hex.json")
    }

    companion object {
        private const val CACHE_SCHEMA_VERSION = 2
    }
}
