package com.autolyrics.media

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.security.MessageDigest
import com.autolyrics.lyrics.ChineseConverter
import com.autolyrics.lyrics.KuGouClient
import com.autolyrics.lyrics.LrcApiClient
import com.autolyrics.lyrics.LrcLibClient
import com.autolyrics.lyrics.LrcParser
import com.autolyrics.lyrics.LyricsCache
import com.autolyrics.lyrics.LyricsMatcher
import com.autolyrics.lyrics.LyricsTranslator
import com.autolyrics.lyrics.MetadataCleaner
import com.autolyrics.lyrics.NetEaseClient
import com.autolyrics.lyrics.SyncLrcClient
import com.autolyrics.model.LyricLine
import com.autolyrics.model.LyricsState
import com.autolyrics.model.LyricsStatus
import com.autolyrics.model.TrackInfo
import com.autolyrics.util.AlbumColorExtractor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class MediaTracker private constructor(context: Context) {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private val prefs: SharedPreferences =
        context.getSharedPreferences("auto_lyrics_prefs", Context.MODE_PRIVATE)
    private val trackOffsetPrefs: SharedPreferences =
        context.getSharedPreferences("auto_lyrics_track_offsets", Context.MODE_PRIVATE)
    private val lyricsCache = LyricsCache(context)

    private val _state = MutableStateFlow(LyricsState())
    val state: StateFlow<LyricsState> = _state.asStateFlow()

    private var activeController: MediaController? = null
    private var lastPositionMs: Long = 0
    private var lastPositionUpdateTime: Long = 0
    private var playbackSpeed: Float = 1.0f
    private var fetchJob: Job? = null
    private var prefetchJob: Job? = null
    private var artJob: Job? = null
    private var translationJob: Job? = null
    private var pendingTrack: TrackInfo? = null
    private var pendingArt: Bitmap? = null
    private var lyricsOffsetMs: Long = 0L

    // Keep unconverted lyrics in memory so S2T toggling updates immediately without refetching
    private var rawCurrentLines: List<LyricLine> = emptyList()
    private var rawCurrentSource: String = ""

    init {
        // Per-song offsets are loaded dynamically when each track becomes active
        lyricsOffsetMs = 0L
        _state.value = _state.value.copy(offsetMs = 0L)
    }

    private val positionChecker = object : Runnable {
        override fun run() {
            updateCurrentPosition()
            if (_state.value.isPlaying) {
                handler.postDelayed(this, 150)
            }
        }
    }

    private val trackChangeRunnable = Runnable {
        val track = pendingTrack ?: return@Runnable
        val art = pendingArt
        val current = _state.value.track
        if (track.title == current?.title && track.artist == current.artist) return@Runnable

        translationJob?.cancel()
        rawCurrentLines = emptyList()
        rawCurrentSource = ""
        lyricsOffsetMs = getTrackOffset(track)
        _state.value = _state.value.copy(
            track = track,
            lines = emptyList(),
            currentIndex = -1,
            currentWordIndex = -1,
            status = LyricsStatus.LOADING,
            source = "",
            offsetMs = lyricsOffsetMs,
            albumArt = art,
            albumColors = null,
            translatedLines = null,
            detectedLanguage = null
        )
        fetchLyrics(track)
        extractAlbumColors(art)
    }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            handleMetadataChanged(metadata)
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            handlePlaybackStateChanged(state)
        }

        override fun onSessionDestroyed() {
            onMediaSessionChanged(null)
        }
    }

    fun adjustOffset(deltaMs: Long) {
        val track = _state.value.track ?: return
        setOffsetForTrack(track, lyricsOffsetMs + deltaMs)
    }

    fun resetOffset() {
        val track = _state.value.track ?: return
        setOffsetForTrack(track, 0L)
    }

    fun resumePlayback() {
        activeController?.transportControls?.play()
    }

    fun setOffset(ms: Long) {
        val track = _state.value.track ?: return
        setOffsetForTrack(track, ms)
    }

    private fun setOffsetForTrack(track: TrackInfo, ms: Long) {
        lyricsOffsetMs = ms
        val key = trackOffsetKey(track.title, track.artist)
        val editor = trackOffsetPrefs.edit()
        if (ms == 0L) {
            editor.remove(key)
        } else {
            editor.putLong(key, ms)
        }
        editor.apply()
        _state.value = _state.value.copy(offsetMs = lyricsOffsetMs)
        updateCurrentPosition()
    }

    private fun getTrackOffset(track: TrackInfo): Long {
        return trackOffsetPrefs.getLong(trackOffsetKey(track.title, track.artist), 0L)
    }

    private fun trackOffsetKey(title: String, artist: String): String {
        val raw = "${title.lowercase().trim()}|${artist.lowercase().trim()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return buildString(16) {
            for (i in 0 until 8) {
                append("%02x".format(digest[i]))
            }
        }
    }

    fun isS2tEnabled(): Boolean = prefs.getBoolean(PREF_S2T_ENABLED, true)

    fun isChineseSourcesEnabled(): Boolean = prefs.getBoolean(PREF_CHINESE_SOURCES_ENABLED, true)

    fun getLrcApiUrl(): String = prefs.getString(PREF_LRCAPI_URL, "").orEmpty()

    fun refreshDisplayLyrics() {
        val currentState = _state.value
        if (rawCurrentLines.isEmpty()) return
        if (currentState.status != LyricsStatus.FOUND && currentState.status != LyricsStatus.PLAIN_ONLY) return

        val displayLines = applyDisplayConversion(rawCurrentLines)
        _state.value = currentState.copy(lines = displayLines)
        updateCurrentPosition()
    }

    fun refetchCurrentTrack() {
        val track = _state.value.track ?: return
        lyricsCache.remove(track.title, track.artist)
        translationJob?.cancel()
        rawCurrentLines = emptyList()
        rawCurrentSource = ""
        _state.value = _state.value.copy(
            lines = emptyList(),
            currentIndex = -1,
            currentWordIndex = -1,
            status = LyricsStatus.LOADING,
            source = "",
            translatedLines = null,
            detectedLanguage = null
        )
        fetchLyrics(track, bypassCache = true)
    }

    fun clearCache(): Int {
        return lyricsCache.clearAll()
    }

    private fun applyDisplayConversion(lines: List<LyricLine>): List<LyricLine> {
        return if (isS2tEnabled()) {
            ChineseConverter.convertLinesToTraditional(lines)
        } else {
            lines
        }
    }

    fun getCurrentPositionMs(): Long {
        val basePos = if (!_state.value.isPlaying) {
            lastPositionMs
        } else {
            val elapsed = SystemClock.elapsedRealtime() - lastPositionUpdateTime
            lastPositionMs + (elapsed * playbackSpeed).toLong()
        }
        return basePos + lyricsOffsetMs
    }

    private fun updateCurrentPosition() {
        val currentState = _state.value
        val lines = currentState.lines
        if (lines.isEmpty() || currentState.status != LyricsStatus.FOUND) return

        val posMs = getCurrentPositionMs()

        var newLineIndex = -1
        for (i in lines.indices) {
            if (lines[i].timeMs <= posMs) {
                newLineIndex = i
            } else {
                break
            }
        }

        var newWordIndex = -1
        if (newLineIndex >= 0) {
            val words = lines[newLineIndex].words
            if (words.isNotEmpty()) {
                for (i in words.indices) {
                    if (words[i].timeMs <= posMs) {
                        newWordIndex = i
                    } else {
                        break
                    }
                }
            }
        }

        if (newLineIndex != currentState.currentIndex || newWordIndex != currentState.currentWordIndex) {
            _state.value = currentState.copy(
                currentIndex = newLineIndex,
                currentWordIndex = newWordIndex
            )
        }
    }

    fun onMediaSessionChanged(controller: MediaController?) {
        activeController?.unregisterCallback(mediaCallback)
        activeController = controller

        if (controller == null) {
            handler.removeCallbacks(positionChecker)
            handler.removeCallbacks(trackChangeRunnable)
            artJob?.cancel()
            rawCurrentLines = emptyList()
            rawCurrentSource = ""
            lyricsOffsetMs = 0L
            _state.value = LyricsState(offsetMs = 0L)
            return
        }

        controller.registerCallback(mediaCallback)
        handleMetadataChanged(controller.metadata)
        handlePlaybackStateChanged(controller.playbackState)
    }

    private fun handleMetadataChanged(metadata: MediaMetadata?) {
        if (metadata == null) return

        val rawTitle = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: return
        val rawArtist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: ""
        val rawAlbum = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        val duration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION)

        val title = MetadataCleaner.cleanTitle(rawTitle)
        val artist = MetadataCleaner.cleanArtist(rawArtist)
        val album = MetadataCleaner.cleanAlbum(rawAlbum)

        val art = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)

        val newTrack = TrackInfo(title, artist, album, duration)
        val current = _state.value.track

        if (current != null && newTrack.title == current.title && newTrack.artist == current.artist) {
            if (art != null && _state.value.albumArt == null) {
                _state.value = _state.value.copy(albumArt = art)
                extractAlbumColors(art)
            }
            return
        }

        pendingTrack = newTrack
        pendingArt = art
        handler.removeCallbacks(trackChangeRunnable)
        handler.postDelayed(trackChangeRunnable, 600)
    }

    private fun extractAlbumColors(bitmap: Bitmap?) {
        artJob?.cancel()
        if (bitmap == null) return
        artJob = scope.launch(Dispatchers.Default) {
            val colors = AlbumColorExtractor.extract(bitmap)
            withContext(Dispatchers.Main) {
                _state.value = _state.value.copy(albumColors = colors)
            }
        }
    }

    private fun handlePlaybackStateChanged(pbState: PlaybackState?) {
        if (pbState == null) return

        val isPlaying = pbState.state == PlaybackState.STATE_PLAYING
        lastPositionMs = pbState.position
        lastPositionUpdateTime = pbState.lastPositionUpdateTime
        if (lastPositionUpdateTime == 0L) {
            lastPositionUpdateTime = SystemClock.elapsedRealtime()
        }
        playbackSpeed = if (pbState.playbackSpeed > 0) pbState.playbackSpeed else 1.0f

        _state.value = _state.value.copy(isPlaying = isPlaying)

        handler.removeCallbacks(positionChecker)
        if (isPlaying) {
            handler.post(positionChecker)
        }
    }

    private fun fetchLyrics(track: TrackInfo, bypassCache: Boolean = false) {
        fetchJob?.cancel()
        fetchJob = scope.launch(Dispatchers.IO) {
            try {
                val cached = if (!bypassCache) lyricsCache.get(track.title, track.artist) else null
                if (cached != null) {
                    val (rawLines, status, source) = cached
                    val displayLines = applyDisplayConversion(rawLines)
                    withContext(Dispatchers.Main) {
                        if (_state.value.track != track) return@withContext
                        rawCurrentLines = rawLines
                        rawCurrentSource = source
                        _state.value = _state.value.copy(
                            lines = displayLines,
                            currentIndex = -1,
                            currentWordIndex = -1,
                            status = status,
                            source = "$source (cached)"
                        )
                        if (status == LyricsStatus.FOUND) {
                            updateCurrentPosition()
                        }
                        translateIfNeeded(displayLines, track)
                    }

                    val cacheAge = lyricsCache.getAge(track.title, track.artist)
                    if (cacheAge < CACHE_REFRESH_MS) {
                        prefetchNextSong()
                        return@launch
                    }
                }

                val result = fetchFromProviders(track)

                withContext(Dispatchers.Main) {
                    if (_state.value.track != track) return@withContext

                    if (result != null) {
                        lyricsCache.put(track.title, track.artist, result.lines, result.status, result.source)
                        rawCurrentLines = result.lines
                        rawCurrentSource = result.source
                        val displayLines = applyDisplayConversion(result.lines)
                        _state.value = _state.value.copy(
                            lines = displayLines,
                            currentIndex = -1,
                            currentWordIndex = -1,
                            status = result.status,
                            source = result.source
                        )
                        if (result.status == LyricsStatus.FOUND) {
                            updateCurrentPosition()
                        }
                        translateIfNeeded(displayLines, track)
                    } else if (cached == null) {
                        _state.value = _state.value.copy(
                            status = LyricsStatus.NOT_FOUND,
                            source = ""
                        )
                    }
                }

                prefetchNextSong()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    if (_state.value.track == track && _state.value.status == LyricsStatus.LOADING) {
                        _state.value = _state.value.copy(
                            status = LyricsStatus.ERROR,
                            source = ""
                        )
                    }
                }
            }
        }
    }

    private fun fetchFromProviders(track: TrackInfo): FetchResult? {
        val customLrcApi = getLrcApiUrl().trim()
        val useChineseSources = isChineseSourcesEnabled()
        val isCjkTrack = ChineseConverter.containsCjk(track.title) ||
            ChineseConverter.containsCjk(track.artist)

        val providers = mutableListOf<() -> FetchResult?>()

        // 1. User-configured LrcApi always takes top priority when set
        if (customLrcApi.isNotBlank()) {
            providers.add { fetchFromLrcApi(customLrcApi, track) }
        }

        if (isCjkTrack) {
            // For Chinese/CJK tracks, query Chinese-friendly sources first for maximum hit rate
            if (useChineseSources) {
                providers.add { fetchFromNetEase(track) }
                providers.add { fetchFromKuGou(track) }
            }
            providers.add { fetchFromLrcLib(track) }
            providers.add { fetchFromSyncLrc(track) }
        } else {
            // For Western/non-CJK tracks, preserve SyncLRC karaoke first, then LRCLIB, then CN fallback
            providers.add { fetchFromSyncLrc(track) }
            providers.add { fetchFromLrcLib(track) }
            if (useChineseSources) {
                providers.add { fetchFromNetEase(track) }
                providers.add { fetchFromKuGou(track) }
            }
        }

        var plainFallback: FetchResult? = null
        for (provider in providers) {
            val res = provider() ?: continue
            if (res.status == LyricsStatus.FOUND) {
                return res
            }
            if (plainFallback == null && res.status == LyricsStatus.PLAIN_ONLY) {
                plainFallback = res
            }
        }

        return plainFallback
    }

    private fun prefetchNextSong() {
        prefetchJob?.cancel()
        prefetchJob = scope.launch(Dispatchers.IO) {
            try {
                val controller = activeController ?: return@launch
                val queue = controller.queue ?: return@launch
                val currentTitle = _state.value.track?.title ?: return@launch
                val currentArtist = _state.value.track?.artist ?: return@launch

                var foundCurrent = false
                for (item in queue) {
                    val desc = item.description
                    val title = MetadataCleaner.cleanTitle(desc.title?.toString() ?: continue)
                    val artist = MetadataCleaner.cleanArtist(desc.subtitle?.toString() ?: "")

                    if (!foundCurrent) {
                        if (title.equals(currentTitle, ignoreCase = true) &&
                            artist.equals(currentArtist, ignoreCase = true)
                        ) {
                            foundCurrent = true
                        }
                        continue
                    }

                    if (lyricsCache.get(title, artist) != null) return@launch

                    val nextTrack = TrackInfo(title, artist, "", 0)
                    val result = fetchFromProviders(nextTrack)
                    if (result != null) {
                        lyricsCache.put(title, artist, result.lines, result.status, result.source)
                    }
                    return@launch
                }
            } catch (_: Exception) {
                // prefetch failures are non-fatal
            }
        }
    }

    private data class FetchResult(
        val lines: List<LyricLine>,
        val status: LyricsStatus,
        val source: String
    )

    private fun parseGenericLrc(raw: String, sourceLabel: String): FetchResult? {
        if (!LyricsMatcher.isMeaningfulLyrics(raw)) return null
        if (LyricsMatcher.hasSyncedTimestamps(raw)) {
            val lines = LrcParser.parse(raw)
            val hasRealText = lines.any { it.text != "♪" && it.text.isNotBlank() }
            if (hasRealText) return FetchResult(lines, LyricsStatus.FOUND, "$sourceLabel · Synced")
        }
        val plainLines = raw.lines()
            .map { it.replace(Regex("""\[[^\]]*]"""), "").trim() }
            .filter { it.isNotBlank() }
            .map { text -> LyricLine(0L, text) }
        return if (plainLines.isNotEmpty()) {
            FetchResult(plainLines, LyricsStatus.PLAIN_ONLY, "$sourceLabel · Plain")
        } else null
    }

    private fun fetchFromLrcApi(baseUrl: String, track: TrackInfo): FetchResult? {
        val result = try {
            LrcApiClient.getLyrics(baseUrl, track)
        } catch (_: Exception) {
            null
        } ?: return null
        return parseGenericLrc(result.lyrics, "LrcApi")
    }

    private fun fetchFromNetEase(track: TrackInfo): FetchResult? {
        val result = try {
            NetEaseClient.getLyrics(track)
        } catch (_: Exception) {
            null
        } ?: return null
        return parseGenericLrc(result.lyrics, "NetEase")
    }

    private fun fetchFromKuGou(track: TrackInfo): FetchResult? {
        val result = try {
            KuGouClient.getLyrics(track)
        } catch (_: Exception) {
            null
        } ?: return null
        return parseGenericLrc(result.lyrics, "KuGou")
    }

    private fun fetchFromSyncLrc(track: TrackInfo): FetchResult? {
        val durationSec = if (track.durationMs > 0) (track.durationMs / 1000).toInt() else 0
        val variants = MetadataCleaner.buildQueryVariants(track, includeTitleOnly = false)
        var plainFallback: FetchResult? = null

        for (v in variants.take(2)) {
            val result = try {
                SyncLrcClient.getLyrics(v.title, v.artist, durationSec)
            } catch (_: Exception) {
                null
            } ?: continue

            val parsed = when (result.type) {
                SyncLrcClient.LyricsType.KARAOKE -> {
                    val lines = LrcParser.parseKaraoke(result.lyrics)
                    val hasRealText = lines.any { it.text != "♪" && it.text.isNotBlank() }
                    if (hasRealText) FetchResult(lines, LyricsStatus.FOUND, "SyncLRC · Karaoke")
                    else null
                }
                SyncLrcClient.LyricsType.SYNCED -> {
                    val lines = LrcParser.parse(result.lyrics)
                    val hasRealText = lines.any { it.text != "♪" && it.text.isNotBlank() }
                    if (hasRealText) FetchResult(lines, LyricsStatus.FOUND, "SyncLRC · Synced")
                    else null
                }
                SyncLrcClient.LyricsType.PLAIN -> {
                    val lines = result.lyrics.lines()
                        .filter { it.isNotBlank() }
                        .map { text -> LyricLine(0L, text) }
                    if (lines.isNotEmpty()) FetchResult(lines, LyricsStatus.PLAIN_ONLY, "SyncLRC · Plain")
                    else null
                }
            } ?: continue

            if (parsed.status == LyricsStatus.FOUND) return parsed
            if (plainFallback == null) plainFallback = parsed
        }

        return plainFallback
    }

    private fun fetchFromLrcLib(track: TrackInfo): FetchResult? {
        val durationSec = if (track.durationMs > 0) (track.durationMs / 1000).toInt() else 0

        val result = try {
            LrcLibClient.getLyrics(
                trackName = track.title,
                artistName = track.artist,
                albumName = track.album,
                durationSec = durationSec
            )
        } catch (_: Exception) {
            null
        } ?: return null

        if (!result.syncedLyrics.isNullOrBlank()) {
            val lines = LrcParser.parse(result.syncedLyrics)
            val hasRealText = lines.any { it.text != "♪" && it.text.isNotBlank() }
            if (hasRealText) return FetchResult(lines, LyricsStatus.FOUND, "LRCLIB · Synced")
        }

        if (!result.plainLyrics.isNullOrBlank()) {
            val lines = result.plainLyrics.lines()
                .filter { it.isNotBlank() }
                .map { text -> LyricLine(0L, text) }
            if (lines.isNotEmpty()) return FetchResult(lines, LyricsStatus.PLAIN_ONLY, "LRCLIB · Plain")
        }

        return null
    }

    private fun translateIfNeeded(lines: List<LyricLine>, track: TrackInfo) {
        if (!prefs.getBoolean(PREF_TRANSLATION_ENABLED, false)) return
        translationJob?.cancel()
        translationJob = scope.launch(Dispatchers.IO) {
            try {
                val result = LyricsTranslator.translateLines(lines) ?: return@launch
                withContext(Dispatchers.Main) {
                    if (_state.value.track == track) {
                        _state.value = _state.value.copy(
                            translatedLines = result.translatedLines,
                            detectedLanguage = result.detectedLanguage
                        )
                    }
                }
            } catch (_: Exception) { }
        }
    }

    companion object {
        const val PREF_S2T_ENABLED = "s2t_enabled"
        const val PREF_CHINESE_SOURCES_ENABLED = "chinese_sources_enabled"
        const val PREF_LRCAPI_URL = "lrcapi_url"
        const val PREF_TRANSLATION_ENABLED = "translation_enabled"

        private const val CACHE_REFRESH_MS = 7L * 24 * 60 * 60 * 1000

        @Volatile
        private var instance: MediaTracker? = null

        fun init(context: Context) {
            getInstance(context)
        }

        fun getInstance(context: Context): MediaTracker {
            return instance ?: synchronized(this) {
                instance ?: MediaTracker(context.applicationContext).also { instance = it }
            }
        }
    }
}
