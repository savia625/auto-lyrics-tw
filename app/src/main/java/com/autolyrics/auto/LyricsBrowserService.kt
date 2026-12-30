package com.autolyrics.auto

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.media.MediaBrowserServiceCompat
import com.autolyrics.R
import com.autolyrics.lyrics.ChineseConverter
import com.autolyrics.media.MediaTracker
import com.autolyrics.model.LyricLine
import com.autolyrics.model.LyricsState
import com.autolyrics.model.LyricsStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

class LyricsBrowserService : MediaBrowserServiceCompat() {

    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var mediaTracker: MediaTracker
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())

    private var lastNotifyTime = 0L
    private var pendingNotify = false
    private var displayedWindowStart = -1
    private var displayedWindowEnd = -1
    private var displayedCurrentIdx = -1
    private var displayedOffsetMs = Long.MIN_VALUE
    private var displayedStatus: LyricsStatus? = null
    private var displayedTrackKey: String? = null
    private var displayedMetaTrackKey: String? = null
    private var lastMetaStatus: LyricsStatus? = null
    private var lastMetaIsPlaying: Boolean? = null
    private var lastMetaOffsetMs: Long = Long.MIN_VALUE
    private var lastMetaLineIdx: Int = -1
    private var lastMetadataUpdateTime = 0L
    private var lastSubtitleText: String? = null
    private var lastRawAlbumArt: Bitmap? = null
    private var lastAlbumArt: Bitmap? = null

    private var aaKaraokeEnabled = true
    private var aaOffsetMs = 0L

    private var lastKaraokeLineIdx = -1
    private var lastKaraokeWordIdx = -1
    private var lastKaraokeText: String? = null

    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
            when (key) {
                "aa_karaoke_enabled" -> {
                    aaKaraokeEnabled = sp.getBoolean(key, true)
                    forceRefresh()
                }
                "aa_offset_ms" -> {
                    aaOffsetMs = sp.getLong(key, 0L)
                    forceRefresh()
                }
                MediaTracker.PREF_S2T_ENABLED -> {
                    lastSubtitleText = null
                    forceRefresh()
                }
            }
        }

    companion object {
        private const val ROOT_ID = "root"
        private const val SYNC_MENU_ID = "sync_menu"
        private const val SYNC_MINUS_ID = "sync_minus"
        private const val SYNC_PLUS_ID = "sync_plus"
        private const val SYNC_MINUS_FAST_ID = "sync_minus_fast"
        private const val SYNC_PLUS_FAST_ID = "sync_plus_fast"
        private const val SYNC_RESET_ID = "sync_reset"
        private const val SYNC_STEP_MS = 200L
        private const val SYNC_FAST_STEP_MS = 1000L
        private const val ACTION_SYNC_MINUS_200 = "com.autolyrics.action.SYNC_MINUS_200"
        private const val ACTION_SYNC_PLUS_200 = "com.autolyrics.action.SYNC_PLUS_200"
        private const val ACTION_SYNC_RESET = "com.autolyrics.action.SYNC_RESET"
        private const val ACTION_SYNC_MINUS_1000 = "com.autolyrics.action.SYNC_MINUS_1000"
        private const val ACTION_SYNC_PLUS_1000 = "com.autolyrics.action.SYNC_PLUS_1000"
        private const val WINDOW_SIZE = 3
        private const val PLAIN_WINDOW_SIZE = 4
        private const val PAD_WIDTH = 60
        private const val NOTIFY_THROTTLE_MS = 500L
        private const val METADATA_THROTTLE_MS = 600L
        private const val BROWSE_KARAOKE_WINDOW_MS = 600L
        private const val SUBTITLE_KARAOKE_WINDOW_MS = 300L
        private const val SESSION_REFRESH_MS = 5000L
        private const val PLAIN_LOOP_DELAY_MS = 2000L
        private const val MAX_AUTO_ART_DIM = 384
    }

    override fun onCreate() {
        super.onCreate()
        mediaTracker = MediaTracker.getInstance(this)

        val prefs = getSharedPreferences("auto_lyrics_prefs", MODE_PRIVATE)
        aaKaraokeEnabled = prefs.getBoolean("aa_karaoke_enabled", true)
        aaOffsetMs = prefs.getLong("aa_offset_ms", 0L)
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)

        mediaSession = MediaSessionCompat(this, "AutoLyrics").apply {
            setCallback(SessionCallback())
            isActive = true
        }
        sessionToken = mediaSession.sessionToken

        scope.launch {
            mediaTracker.state.collectLatest { state ->
                updateMediaSession(state)
                throttledNotifyChildren(state)
            }
        }

        scope.launch {
            while (isActive) {
                delay(200)
                updateSubtitleKaraoke()
            }
        }

        scope.launch {
            while (isActive) {
                delay(PLAIN_LOOP_DELAY_MS)
                val state = mediaTracker.state.value
                if (state.isPlaying && state.status == LyricsStatus.PLAIN_ONLY && state.lines.isNotEmpty()) {
                    throttledNotifyChildren(state)
                }
            }
        }

        scope.launch {
            while (isActive) {
                delay(SESSION_REFRESH_MS)
                val state = mediaTracker.state.value
                if (state.isPlaying && state.track != null) {
                    mediaSession.isActive = true
                    mediaSession.setPlaybackState(buildPlaybackState(state))
                }
            }
        }
    }

    override fun onDestroy() {
        getSharedPreferences("auto_lyrics_prefs", MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(prefsListener)
        scope.cancel()
        mediaSession.isActive = false
        mediaSession.release()
        super.onDestroy()
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot {
        return BrowserRoot(ROOT_ID, null)
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>
    ) {
        val state = mediaTracker.state.value
        val items = mutableListOf<MediaBrowserCompat.MediaItem>()

        if (parentId == SYNC_MENU_ID) {
            buildSyncMenu(state, items)
            result.sendResult(items)
            return
        }

        if (parentId == SYNC_MINUS_ID || parentId == SYNC_PLUS_ID ||
            parentId == SYNC_MINUS_FAST_ID || parentId == SYNC_PLUS_FAST_ID ||
            parentId == SYNC_RESET_ID
        ) {
            result.sendResult(items)
            return
        }

        when (state.status) {
            LyricsStatus.NO_MEDIA -> {
                items.add(buildTextItem("no_media", "Play a song to see lyrics"))
            }
            LyricsStatus.LOADING -> {
                addTrackHeader(state, items)
                items.add(buildTextItem("loading", "Loading lyrics…"))
            }
            LyricsStatus.NOT_FOUND -> {
                addTrackHeader(state, items)
                items.add(buildTextItem("not_found", "No lyrics found for this track"))
            }
            LyricsStatus.ERROR -> {
                addTrackHeader(state, items)
                items.add(buildTextItem("error", "Error loading lyrics"))
            }
            LyricsStatus.FOUND -> {
                addTrackHeader(state, items)
                buildWindowedLyrics(state, items)
                items.add(buildBrowsableItem(SYNC_MENU_ID, "⟳ 本首微調", formatSyncSubtitle(state.offsetMs)))
            }
            LyricsStatus.PLAIN_ONLY -> {
                addTrackHeader(state, items)
                if (state.lines.isEmpty()) {
                    items.add(buildTextItem("empty", "♪"))
                } else {
                    val durationMs = state.track?.durationMs ?: 0
                    val posMs = try {
                        mediaTracker.getCurrentPositionMs().coerceAtLeast(0)
                    } catch (_: Exception) { 0L }

                    val estimatedIdx = if (durationMs > 0) {
                        ((posMs.toFloat() / durationMs) * state.lines.size).toInt()
                            .coerceIn(0, state.lines.size - 1)
                    } else { 0 }

                    val half = PLAIN_WINDOW_SIZE / 2
                    val winStart = maxOf(0, estimatedIdx - half)
                    val winEnd = minOf(state.lines.size, winStart + PLAIN_WINDOW_SIZE)
                    val adjStart = maxOf(0, winEnd - PLAIN_WINDOW_SIZE)

                    for (i in adjStart until winEnd) {
                        val text = state.lines[i].text.ifBlank { "♪" }
                        val trans = state.translatedLines?.getOrNull(i)?.takeIf { it.isNotBlank() }
                        items.add(buildTextItem("line_$i", "    $text", pad = true, subtitle = trans))
                    }
                }
                items.add(buildBrowsableItem(SYNC_MENU_ID, "⟳ 本首微調", formatSyncSubtitle(state.offsetMs)))
            }
        }

        result.sendResult(items)
    }

    private fun formatSyncSubtitle(offsetMs: Long): String {
        val sign = if (offsetMs > 0) "+" else ""
        return "目前 ${sign}${offsetMs}ms · 僅套用此首"
    }

    private fun buildSyncMenu(
        state: LyricsState,
        items: MutableList<MediaBrowserCompat.MediaItem>
    ) {
        val sign = if (state.offsetMs > 0) "+" else ""
        val globalNote = if (aaOffsetMs != 0L) {
            val gSign = if (aaOffsetMs > 0) "+" else ""
            "（全域車機延遲 ${gSign}${aaOffsetMs}ms）"
        } else ""
        items.add(
            buildTextItem(
                "sync_offset",
                "本首微調：${sign}${state.offsetMs}ms",
                subtitle = "僅套用這首歌$globalNote · 播放畫面按 − / + 可連續調整不跳出"
            )
        )

        if (state.lines.isNotEmpty()) {
            val posMs = getAaPositionMs()
            val idx = if (state.status == LyricsStatus.FOUND) {
                findLineIndex(state.lines, posMs).coerceAtLeast(0)
            } else {
                val durationMs = state.track?.durationMs ?: 0
                if (durationMs > 0) {
                    ((posMs.toFloat() / durationMs) * state.lines.size).toInt()
                        .coerceIn(0, state.lines.size - 1)
                } else 0
            }

            val curLine = state.lines.getOrNull(idx)
            val curText = if (curLine != null && aaKaraokeEnabled && curLine.words.isNotEmpty()) {
                buildKaraokeText(curLine, idx, posMs, BROWSE_KARAOKE_WINDOW_MS)
            } else {
                curLine?.text ?: "♪"
            }
            val curTrans = state.translatedLines?.getOrNull(idx)?.takeIf { it.isNotBlank() }
            items.add(buildTextItem("sync_cur", "▶  $curText", pad = true, subtitle = curTrans))
        }

        items.add(buildTextItem(SYNC_MINUS_ID, "⏪  − 0.2 秒", subtitle = "會切到播放畫面，可直接連按 − / + 微調"))
        items.add(buildTextItem(SYNC_PLUS_ID, "⏩  + 0.2 秒", subtitle = "會切到播放畫面，可直接連按 − / + 微調"))
        items.add(buildTextItem(SYNC_MINUS_FAST_ID, "⏮  − 1.0 秒"))
        items.add(buildTextItem(SYNC_PLUS_FAST_ID, "⏭  + 1.0 秒"))
        items.add(buildTextItem(SYNC_RESET_ID, "↺  本首歸零 (0ms)"))
    }

    private fun addTrackHeader(
        state: LyricsState,
        items: MutableList<MediaBrowserCompat.MediaItem>
    ) {
        val track = state.track ?: return

        val subtitle = buildString {
            append(track.artist)
            val posMs = try {
                mediaTracker.getCurrentPositionMs().coerceAtLeast(0)
            } catch (_: Exception) { -1L }
            if (posMs >= 0 && track.durationMs > 0) {
                append("  ·  ")
                append(formatTime(posMs))
                append(" / ")
                append(formatTime(track.durationMs))
            }
            val typeLabel = lyricsTypeLabel(state)
            if (typeLabel.isNotBlank()) {
                append("  ·  ")
                append(typeLabel)
            }
        }

        val descBuilder = MediaDescriptionCompat.Builder()
            .setMediaId("header")
            .setTitle(track.title)
            .setSubtitle(subtitle)

        val headerArt = state.albumArt ?: lastAlbumArt
        headerArt?.let { art ->
            descBuilder.setIconBitmap(art)
        }

        items.add(
            MediaBrowserCompat.MediaItem(
                descBuilder.build(),
                MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
            )
        )
    }

    private fun formatTime(ms: Long): String {
        val totalSec = ms / 1000
        val min = totalSec / 60
        val sec = totalSec % 60
        return "%d:%02d".format(min, sec)
    }

    private fun buildWindowedLyrics(
        state: LyricsState,
        items: MutableList<MediaBrowserCompat.MediaItem>
    ) {
        val lines = state.lines
        if (lines.isEmpty()) {
            items.add(buildTextItem("empty", "♪"))
            return
        }

        val posMs = getAaPositionMs()
        val aaCurrentIdx = findLineIndex(lines, posMs).coerceAtLeast(0)
        val half = WINDOW_SIZE / 2

        val windowStart = maxOf(0, aaCurrentIdx - half)
        val windowEnd = minOf(lines.size, windowStart + WINDOW_SIZE)
        val adjustedStart = maxOf(0, windowEnd - WINDOW_SIZE)

        for (i in adjustedStart until windowEnd) {
            val line = lines[i]
            val isCurrent = i == aaCurrentIdx
            val prefix = if (isCurrent) "▶  " else "    "

            val text = if (isCurrent && aaKaraokeEnabled && line.words.isNotEmpty()) {
                buildKaraokeText(line, i, posMs, BROWSE_KARAOKE_WINDOW_MS)
            } else {
                line.text.ifBlank { "♪" }
            }

            val trans = state.translatedLines?.getOrNull(i)?.takeIf { it.isNotBlank() }
            items.add(buildTextItem("line_$i", "$prefix$text", pad = true, subtitle = trans))
        }
    }

    private fun buildTextItem(id: String, text: String, pad: Boolean = false, subtitle: String? = null): MediaBrowserCompat.MediaItem {
        val title = if (pad) text.padEnd(PAD_WIDTH) else text
        val builder = MediaDescriptionCompat.Builder()
            .setMediaId(id)
            .setTitle(title)
        if (!subtitle.isNullOrBlank()) builder.setSubtitle(subtitle)
        return MediaBrowserCompat.MediaItem(
            builder.build(),
            MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
        )
    }

    private fun buildBrowsableItem(id: String, title: String, subtitle: String): MediaBrowserCompat.MediaItem {
        return MediaBrowserCompat.MediaItem(
            MediaDescriptionCompat.Builder()
                .setMediaId(id)
                .setTitle(title)
                .setSubtitle(subtitle)
                .build(),
            MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
        )
    }

    private fun lyricsTypeLabel(state: LyricsState): String {
        val lang = state.detectedLanguage?.uppercase()
        val suffix = if (lang != null) " · $lang" else ""
        return when (state.status) {
            LyricsStatus.FOUND -> {
                val hasKaraoke = state.lines.any { it.words.isNotEmpty() }
                if (hasKaraoke && aaKaraokeEnabled) "⟳ Karaoke$suffix" else "⟳ Synced$suffix"
            }
            LyricsStatus.PLAIN_ONLY -> "⟳ Not synced$suffix"
            else -> "⟳ Sync"
        }
    }

    // --- Karaoke helpers ---

    private fun getAaPositionMs(): Long {
        return try {
            mediaTracker.getCurrentPositionMs() + aaOffsetMs
        } catch (_: Exception) {
            0L
        }
    }

    private fun findLineIndex(lines: List<LyricLine>, posMs: Long): Int {
        var idx = -1
        for (i in lines.indices) {
            if (lines[i].timeMs <= posMs) idx = i
            else break
        }
        return idx
    }

    private fun buildKaraokeText(line: LyricLine, lineIdx: Int, posMs: Long, windowMs: Long): String {
        val words = line.words
        if (words.isEmpty()) return line.text

        var currentIdx = -1
        for (i in words.indices) {
            if (words[i].timeMs <= posMs) currentIdx = i
            else break
        }
        if (currentIdx < 0) return line.text

        val sameLine = lineIdx == lastKaraokeLineIdx
        if (sameLine && currentIdx <= lastKaraokeWordIdx && lastKaraokeText != null) {
            return lastKaraokeText!!
        }

        var endIdx = currentIdx
        for (i in (currentIdx + 1) until words.size) {
            if (words[i].timeMs <= posMs + windowMs) endIdx = i
            else break
        }

        if (sameLine) {
            endIdx = maxOf(endIdx, lastKaraokeWordIdx)
        }

        lastKaraokeLineIdx = lineIdx
        lastKaraokeWordIdx = currentIdx
        val sb = StringBuilder()
        for (i in words.indices) {
            if (i == currentIdx) sb.append("【")
            sb.append(words[i].text)
            if (i == endIdx) sb.append("】")
            if (i < words.size - 1) {
                val prevLast = words[i].text.lastOrNull()
                val nextFirst = words[i + 1].text.firstOrNull()
                val bothCjk = prevLast != null && nextFirst != null &&
                    ChineseConverter.isCjkChar(prevLast) && ChineseConverter.isCjkChar(nextFirst)
                if (!bothCjk) sb.append(" ")
            }
        }
        lastKaraokeText = sb.toString()
        return lastKaraokeText!!
    }

    private fun resetKaraokeState() {
        lastKaraokeLineIdx = -1
        lastKaraokeWordIdx = -1
        lastKaraokeText = null
    }

    private fun getSubtitleText(state: LyricsState): String {
        val posMs = getAaPositionMs()

        if (state.status == LyricsStatus.FOUND) {
            val lineIdx = findLineIndex(state.lines, posMs)
            val line = state.lines.getOrNull(lineIdx)
            if (line != null) {
                val original = if (aaKaraokeEnabled && line.words.isNotEmpty()) {
                    buildKaraokeText(line, lineIdx, posMs, SUBTITLE_KARAOKE_WINDOW_MS)
                } else {
                    line.text
                }
                val trans = state.translatedLines?.getOrNull(lineIdx)?.takeIf { it.isNotBlank() }
                return if (trans != null) "$original · $trans" else original
            }
        }

        if (state.status == LyricsStatus.PLAIN_ONLY && state.lines.isNotEmpty()) {
            val durationMs = state.track?.durationMs ?: 0
            val idx = if (durationMs > 0) {
                ((posMs.toFloat() / durationMs) * state.lines.size).toInt()
                    .coerceIn(0, state.lines.size - 1)
            } else { 0 }
            val original = state.lines[idx].text
            val trans = state.translatedLines?.getOrNull(idx)?.takeIf { it.isNotBlank() }
            return if (trans != null) "$original · $trans" else original
        }

        return when (state.status) {
            LyricsStatus.LOADING -> "Loading lyrics…"
            LyricsStatus.NOT_FOUND -> "No lyrics found"
            LyricsStatus.ERROR -> "Error loading lyrics"
            else -> ""
        }
    }

    // --- MediaSession management ---

    private fun trackKeyOf(state: LyricsState): String? {
        val track = state.track ?: return null
        return "${track.title}|${track.artist}"
    }

    private fun scaleBitmapForAuto(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        if (w <= MAX_AUTO_ART_DIM && h <= MAX_AUTO_ART_DIM) return source
        val ratio = MAX_AUTO_ART_DIM.toFloat() / maxOf(w, h).toFloat()
        val nw = (w * ratio).toInt().coerceAtLeast(1)
        val nh = (h * ratio).toInt().coerceAtLeast(1)
        return try {
            Bitmap.createScaledBitmap(source, nw, nh, true)
        } catch (_: Throwable) {
            source
        }
    }

    private fun buildBaseMetadata(state: LyricsState): MediaMetadataCompat.Builder {
        val metaBuilder = MediaMetadataCompat.Builder()

        state.track?.let { track ->
            metaBuilder.putString(MediaMetadataCompat.METADATA_KEY_TITLE, track.title)
            metaBuilder.putString(MediaMetadataCompat.METADATA_KEY_ARTIST, track.artist)
            metaBuilder.putString(MediaMetadataCompat.METADATA_KEY_ALBUM, track.album)
            if (track.durationMs > 0) {
                metaBuilder.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, track.durationMs)
            }
            // Keep title clean on Coolwalk compact sidebar cards instead of cramming artist into title
            metaBuilder.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, track.title)
        }

        val rawArt = state.albumArt
        if (rawArt != null && rawArt !== lastRawAlbumArt) {
            lastRawAlbumArt = rawArt
            lastAlbumArt = scaleBitmapForAuto(rawArt)
        }
        lastAlbumArt?.let { art ->
            metaBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
        }

        return metaBuilder
    }

    private fun updateMediaSession(state: LyricsState, force: Boolean = false) {
        val trackKey = trackKeyOf(state)
        val trackChanged = trackKey != displayedMetaTrackKey
        if (trackChanged) {
            displayedMetaTrackKey = trackKey
            mediaSession.isActive = true
            lastSubtitleText = null
            lastRawAlbumArt = null
            lastAlbumArt = null
            lastMetaLineIdx = -1
            resetKaraokeState()
        }

        val artChanged = state.albumArt != null && state.albumArt !== lastRawAlbumArt
        val statusChanged = state.status != lastMetaStatus
        val playingChanged = state.isPlaying != lastMetaIsPlaying
        val offsetChanged = state.offsetMs != lastMetaOffsetMs

        val posMs = getAaPositionMs()
        val currentLineIdx = if (state.status == LyricsStatus.FOUND) {
            findLineIndex(state.lines, posMs)
        } else -1
        val lineChanged = currentLineIdx != lastMetaLineIdx

        val subtitleText = getSubtitleText(state)
        val subtitleChanged = subtitleText != lastSubtitleText
        val now = System.currentTimeMillis()
        val canUpdateMeta = force || trackChanged || artChanged || statusChanged ||
            (subtitleChanged && (lineChanged || (now - lastMetadataUpdateTime) >= METADATA_THROTTLE_MS))

        if (canUpdateMeta) {
            val metaBuilder = buildBaseMetadata(state)
            if (subtitleText.isNotBlank()) {
                metaBuilder.putString(
                    MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE,
                    subtitleText
                )
            }
            lastSubtitleText = subtitleText
            lastMetaStatus = state.status
            lastMetaLineIdx = currentLineIdx
            lastMetadataUpdateTime = now
            mediaSession.setMetadata(metaBuilder.build())
        }

        if (force || trackChanged || playingChanged || statusChanged || offsetChanged) {
            lastMetaIsPlaying = state.isPlaying
            lastMetaOffsetMs = state.offsetMs
            mediaSession.setPlaybackState(buildPlaybackState(state))
        }
    }

    private fun updateSubtitleKaraoke() {
        val state = mediaTracker.state.value
        if (!state.isPlaying) return
        if (state.status != LyricsStatus.FOUND && state.status != LyricsStatus.PLAIN_ONLY) return

        val posMs = getAaPositionMs()
        val currentLineIdx = if (state.status == LyricsStatus.FOUND) {
            findLineIndex(state.lines, posMs)
        } else -1
        val lineChanged = currentLineIdx != lastMetaLineIdx

        val subtitleText = getSubtitleText(state)
        if (subtitleText == lastSubtitleText) return

        val now = System.currentTimeMillis()
        if (!lineChanged && (now - lastMetadataUpdateTime) < METADATA_THROTTLE_MS) return

        lastSubtitleText = subtitleText
        lastMetaLineIdx = currentLineIdx
        lastMetadataUpdateTime = now

        val metaBuilder = buildBaseMetadata(state)
        if (subtitleText.isNotBlank()) {
            metaBuilder.putString(
                MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE,
                subtitleText
            )
        }
        // Only update metadata here (do not churn PlaybackState on every word/line tick)
        mediaSession.setMetadata(metaBuilder.build())
    }

    private fun buildPlaybackState(state: LyricsState): PlaybackStateCompat {
        val pbState = if (state.isPlaying) {
            PlaybackStateCompat.STATE_PLAYING
        } else if (state.track != null) {
            PlaybackStateCompat.STATE_PAUSED
        } else {
            PlaybackStateCompat.STATE_NONE
        }

        val position = try {
            mediaTracker.getCurrentPositionMs()
        } catch (_: Exception) {
            0L
        }

        val builder = PlaybackStateCompat.Builder()
            .setState(pbState, position, if (state.isPlaying) 1.0f else 0f)
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_SEEK_TO
            )

        if (state.track != null) {
            builder
                .addCustomAction(ACTION_SYNC_MINUS_200, "歌詞 −0.2s", R.drawable.ic_sync_minus)
                .addCustomAction(ACTION_SYNC_PLUS_200, "歌詞 +0.2s", R.drawable.ic_sync_plus)
                .addCustomAction(ACTION_SYNC_RESET, "歌詞歸零", R.drawable.ic_sync_reset)
                .addCustomAction(ACTION_SYNC_MINUS_1000, "歌詞 −1.0s", R.drawable.ic_sync_minus_fast)
                .addCustomAction(ACTION_SYNC_PLUS_1000, "歌詞 +1.0s", R.drawable.ic_sync_plus_fast)
        }

        return builder.build()
    }

    // --- Throttled browse tree updates ---

    private data class WindowInfo(val start: Int, val end: Int, val currentIdx: Int)

    private fun computeWindow(state: LyricsState): WindowInfo {
        val lines = state.lines
        if (lines.isEmpty()) return WindowInfo(-1, -1, -1)

        val isPlain = state.status == LyricsStatus.PLAIN_ONLY
        val currentIdx = if (isPlain) {
            val durationMs = state.track?.durationMs ?: 0
            val posMs = try {
                mediaTracker.getCurrentPositionMs().coerceAtLeast(0)
            } catch (_: Exception) { 0L }
            if (durationMs > 0) {
                ((posMs.toFloat() / durationMs) * lines.size).toInt()
                    .coerceIn(0, lines.size - 1)
            } else 0
        } else {
            val posMs = getAaPositionMs()
            findLineIndex(lines, posMs).coerceAtLeast(0)
        }

        val winSize = if (isPlain) PLAIN_WINDOW_SIZE else WINDOW_SIZE
        val half = winSize / 2
        val windowStart = maxOf(0, currentIdx - half)
        val windowEnd = minOf(lines.size, windowStart + winSize)
        val adjustedStart = maxOf(0, windowEnd - winSize)
        return WindowInfo(adjustedStart, windowEnd, currentIdx)
    }

    private fun forceRefresh() {
        displayedWindowStart = -1
        displayedWindowEnd = -1
        displayedCurrentIdx = -1
        displayedOffsetMs = Long.MIN_VALUE
        lastNotifyTime = 0L
        resetKaraokeState()
        notifyChildrenChanged(ROOT_ID)
        notifyChildrenChanged(SYNC_MENU_ID)
    }

    private fun throttledNotifyChildren(state: LyricsState) {
        val statusChanged = state.status != displayedStatus
        val trackKey = trackKeyOf(state)
        val trackChanged = trackKey != displayedTrackKey

        if (trackChanged) {
            displayedWindowStart = -1
            displayedWindowEnd = -1
            displayedCurrentIdx = -1
            displayedStatus = state.status
            displayedTrackKey = trackKey
            lastNotifyTime = System.currentTimeMillis()
            handler.removeCallbacksAndMessages(null)
            pendingNotify = false
            resetKaraokeState()
            notifyChildrenChanged(ROOT_ID)
            notifyChildrenChanged(SYNC_MENU_ID)
            return
        }

        val win = computeWindow(state)
        val windowChanged = win.start != displayedWindowStart || win.end != displayedWindowEnd
        val lineChanged = win.currentIdx != displayedCurrentIdx
        val offsetChanged = state.offsetMs != displayedOffsetMs
        val karaokeActive = aaKaraokeEnabled && state.status == LyricsStatus.FOUND
            && state.lines.getOrNull(state.currentIndex)?.words?.isNotEmpty() == true

        if (!windowChanged && !lineChanged && !statusChanged && !offsetChanged && !karaokeActive) return

        displayedWindowStart = win.start
        displayedWindowEnd = win.end
        displayedCurrentIdx = win.currentIdx
        displayedOffsetMs = state.offsetMs
        displayedStatus = state.status

        val now = System.currentTimeMillis()
        val elapsed = now - lastNotifyTime

        if (elapsed >= NOTIFY_THROTTLE_MS) {
            lastNotifyTime = now
            notifyChildrenChanged(ROOT_ID)
            notifyChildrenChanged(SYNC_MENU_ID)
        } else if (!pendingNotify) {
            pendingNotify = true
            handler.postDelayed({
                pendingNotify = false
                lastNotifyTime = System.currentTimeMillis()
                notifyChildrenChanged(ROOT_ID)
                notifyChildrenChanged(SYNC_MENU_ID)
            }, NOTIFY_THROTTLE_MS - elapsed)
        }
    }

    // --- Transport controls ---

    private fun getActiveMediaController(): MediaController? {
        val sessionManager = getSystemService(MEDIA_SESSION_SERVICE)
            as? android.media.session.MediaSessionManager ?: return null
        return try {
            val component = android.content.ComponentName(
                this, com.autolyrics.media.MediaListenerService::class.java
            )
            sessionManager.getActiveSessions(component)
                .firstOrNull { it.packageName != packageName && it.playbackState?.state == PlaybackState.STATE_PLAYING }
                ?: sessionManager.getActiveSessions(component)
                    .firstOrNull { it.packageName != packageName }
        } catch (_: SecurityException) {
            null
        }
    }

    private inner class SessionCallback : MediaSessionCompat.Callback() {
        override fun onPlay() {
            getActiveMediaController()?.transportControls?.play()
        }

        override fun onPause() {
            getActiveMediaController()?.transportControls?.pause()
        }

        override fun onSkipToNext() {
            getActiveMediaController()?.transportControls?.skipToNext()
        }

        override fun onSkipToPrevious() {
            getActiveMediaController()?.transportControls?.skipToPrevious()
        }

        override fun onStop() {
            getActiveMediaController()?.transportControls?.stop()
        }

        override fun onSeekTo(pos: Long) {
            getActiveMediaController()?.transportControls?.seekTo(pos)
        }

        override fun onCustomAction(action: String?, extras: Bundle?) {
            when (action) {
                ACTION_SYNC_MINUS_200 -> applyTrackSyncDelta(-SYNC_STEP_MS)
                ACTION_SYNC_PLUS_200 -> applyTrackSyncDelta(SYNC_STEP_MS)
                ACTION_SYNC_MINUS_1000 -> applyTrackSyncDelta(-SYNC_FAST_STEP_MS)
                ACTION_SYNC_PLUS_1000 -> applyTrackSyncDelta(SYNC_FAST_STEP_MS)
                ACTION_SYNC_RESET -> {
                    mediaTracker.resetOffset()
                    refreshAfterSyncChange()
                }
            }
        }

        private fun applyTrackSyncDelta(deltaMs: Long) {
            mediaTracker.adjustOffset(deltaMs)
            refreshAfterSyncChange()
        }

        private fun refreshAfterSyncChange() {
            resetKaraokeState()
            lastSubtitleText = null
            lastMetaLineIdx = -1
            updateMediaSession(mediaTracker.state.value, force = true)
            forceRefresh()
        }

        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            if (mediaId == null) return

            when (mediaId) {
                SYNC_MINUS_ID -> {
                    applyTrackSyncDelta(-SYNC_STEP_MS)
                    return
                }
                SYNC_PLUS_ID -> {
                    applyTrackSyncDelta(SYNC_STEP_MS)
                    return
                }
                SYNC_MINUS_FAST_ID -> {
                    applyTrackSyncDelta(-SYNC_FAST_STEP_MS)
                    return
                }
                SYNC_PLUS_FAST_ID -> {
                    applyTrackSyncDelta(SYNC_FAST_STEP_MS)
                    return
                }
                SYNC_RESET_ID -> {
                    mediaTracker.resetOffset()
                    refreshAfterSyncChange()
                    return
                }
            }

            if (!mediaId.startsWith("line_")) return
            val index = mediaId.removePrefix("line_").toIntOrNull() ?: return
            val state = mediaTracker.state.value
            if (state.status != LyricsStatus.FOUND) return
            val line = state.lines.getOrNull(index) ?: return
            if (line.timeMs > 0) {
                getActiveMediaController()?.transportControls?.seekTo(line.timeMs)
            }
        }
    }
}
