package com.steel101.musicplayer.player

import android.appwidget.AppWidgetManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.CommandButton
import com.steel101.musicplayer.widget.MusicWidgetProvider
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import coil.ImageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.media.audiofx.Equalizer
import android.media.audiofx.BassBoost
import android.media.audiofx.Virtualizer
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.PresetReverb
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.media3.session.LibraryResult
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.steel101.musicplayer.MusicApplication
import com.steel101.musicplayer.data.Song
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import com.steel101.musicplayer.network.AppDownloader

@kotlin.OptIn(UnstableApi::class)
class MusicService : MediaLibraryService() {

    private val ACTION_START_RADIO = SessionCommand("ACTION_START_RADIO", Bundle.EMPTY)

    private var mediaLibrarySession: MediaLibrarySession? = null
    private lateinit var exoPlayer: ExoPlayer

    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main + kotlinx.coroutines.SupervisorJob())
    private var volumeJob: kotlinx.coroutines.Job? = null

    private var isEqEnabled = false
    private val eqBands = mutableMapOf<Int, Int>()
    private var bassBoostStrength: Int = 0
    private var virtualizerStrength: Int = 0
    private var limiterEnabled = false
    private var skipSilenceEnabled = false
    private var reverbPreset: Int = 0
    private var isReplayGainEnabled = false
    private var currentTrackGain: Float = 0f
    private var isBitPerfectEnabled = false

    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var dynamicsProcessing: DynamicsProcessing? = null
    private var presetReverb: PresetReverb? = null

    private var isFetchingRadio = false

    private data class ResolvedStream(
        val url: String,
        val artworkUrl: String?,
        val mimeType: String? = null
    )

    private fun normalizeStr(s: String?): String {
        return s?.lowercase()?.replace(Regex("[^a-z0-9]"), "") ?: ""
    }

    private fun resolveStreamUrl(url: String): ResolvedStream? {
        return try {
            val fullUrl = if (url.startsWith("/")) "https://www.youtube.com$url" else url
            val youtube = ServiceList.YouTube
            val streamExtractor = youtube.getStreamExtractor(fullUrl)
            streamExtractor.fetchPage()
            val artworkUrl = streamExtractor.thumbnails?.firstOrNull()?.url
            val audioStream = streamExtractor.audioStreams
                .filter { it.format?.suffix?.contains("m4a") == true }
                .maxByOrNull { it.bitrate }
                ?: streamExtractor.audioStreams.maxByOrNull { it.bitrate }

            val streamUrl = audioStream?.url ?: streamExtractor.videoStreams.minByOrNull { it.bitrate }?.url
            if (streamUrl != null) {
                ResolvedStream(streamUrl, artworkUrl, audioStream?.format?.mimeType)
            } else null
        } catch (e: Exception) {
            Log.e("MusicService", "Failed to resolve stream URL for $url", e)
            null
        }
    }

    private fun initAudioEffects(audioSessionId: Int) {
        if (audioSessionId == C.AUDIO_SESSION_ID_UNSET) return

        equalizer?.release()
        bassBoost?.release()
        virtualizer?.release()
        dynamicsProcessing?.release()
        presetReverb?.release()

        try {
            val limiter = DynamicsProcessing.Limiter(
                true,
                true,
                0,
                1.0f,
                50.0f,
                1.0f,
                -1.0f,
                0.0f
            )
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                1,
                false, 0,
                false, 0,
                false, 0,
                true
            ).setPreferredFrameDuration(10.0f)
            .build()

            equalizer = Equalizer(100, audioSessionId)
            bassBoost = BassBoost(100, audioSessionId)
            virtualizer = Virtualizer(100, audioSessionId)
            presetReverb = PresetReverb(100, audioSessionId)

            dynamicsProcessing = DynamicsProcessing(100, audioSessionId, config)
            try {
                dynamicsProcessing?.setLimiterAllChannelsTo(limiter)
            } catch (e: Exception) { Log.e("MusicService", "Limiter config failed", e) }

            applyAllSettings()

            Log.d("MusicService", "Audio effects re-initialized with high priority for session: $audioSessionId")
        } catch (e: Exception) {
            Log.e("MusicService", "Failed to initialize audio effects", e)
        }
    }

    private fun applyAllSettings() {
        if (isBitPerfectEnabled) {
            equalizer?.enabled = false
            bassBoost?.enabled = false
            virtualizer?.enabled = false
            dynamicsProcessing?.enabled = false
            presetReverb?.enabled = false
            return
        }

        val maxBands = equalizer?.numberOfBands?.toInt() ?: 0
        eqBands.forEach { (band, level) ->
            if (band < maxBands) {
                try { equalizer?.setBandLevel(band.toShort(), level.toShort()) } catch (e: Exception) {}
            }
        }
        try { bassBoost?.setStrength(bassBoostStrength.toShort()) } catch (e: Exception) {}
        try { virtualizer?.setStrength(virtualizerStrength.toShort()) } catch (e: Exception) {}
        try { presetReverb?.setPreset(reverbPreset.toShort()) } catch (e: Exception) {}

        equalizer?.enabled = isEqEnabled
        bassBoost?.enabled = isEqEnabled
        virtualizer?.enabled = isEqEnabled
        dynamicsProcessing?.enabled = isEqEnabled && limiterEnabled
        presetReverb?.enabled = isEqEnabled
    }

    private fun applyReplayGain() {
        if (!isReplayGainEnabled || currentTrackGain == 0f) {
            exoPlayer.volume = 1.0f
            return
        }
        val factor = Math.pow(10.0, (currentTrackGain / 20.0)).toFloat().coerceIn(0.1f, 2.0f)
        exoPlayer.volume = factor
        Log.d("MusicService", "Applied ReplayGain: $currentTrackGain dB -> Volume Factor: $factor")
    }

    private fun fadeVolume(targetVolume: Float, durationMs: Long) {
        volumeJob?.cancel()
        if (durationMs <= 0) {
            val baseVolume = if (isReplayGainEnabled && currentTrackGain != 0f) {
                Math.pow(10.0, (currentTrackGain / 20.0)).toFloat().coerceIn(0.1f, 2.0f)
            } else 1.0f
            exoPlayer.volume = targetVolume * baseVolume
            return
        }

        volumeJob = scope.launch {
            val baseVolume = if (isReplayGainEnabled && currentTrackGain != 0f) {
                Math.pow(10.0, (currentTrackGain / 20.0)).toFloat().coerceIn(0.1f, 2.0f)
            } else 1.0f

            val adjustedTarget = targetVolume * baseVolume
            val startVolume = exoPlayer.volume
            val steps = 12
            val delayStep = durationMs / steps
            val volumeStep = (adjustedTarget - startVolume) / steps

            for (i in 1..steps) {
                try {
                    exoPlayer.volume = startVolume + (volumeStep * i)
                    delay(delayStep)
                } catch (e: Exception) {
                    break
                }
            }
            try {
                exoPlayer.volume = adjustedTarget
            } catch (e: Exception) {}
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "ACTION_VOICE_SEARCH" ||
            intent?.action == android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH ||
            intent?.action == android.app.SearchManager.INTENT_ACTION_GLOBAL_SEARCH ||
            intent?.action == Intent.ACTION_SEARCH) {
            val query = intent.getStringExtra("query")
                ?: intent.getStringExtra(android.app.SearchManager.QUERY)
                ?: intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!query.isNullOrEmpty()) {
                playFromSearchQuery(query)
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private var crossfadeDurationMs: Long = 2000

    private fun startRadioForCurrentTrack() {
        try {
            NewPipe.init(AppDownloader(), Localization("US", "en"))
        } catch (e: Exception) {}

        val currentItem = exoPlayer.currentMediaItem
        val title = currentItem?.mediaMetadata?.title?.toString() ?: exoPlayer.mediaMetadata.title?.toString()
        val artist = currentItem?.mediaMetadata?.artist?.toString() ?: exoPlayer.mediaMetadata.artist?.toString()

        if (title.isNullOrEmpty() || artist.isNullOrEmpty()) {
            scope.launch(Dispatchers.IO) {
                try {
                    val repository = (application as MusicApplication).repository
                    val firstSong = repository.getSongs().firstOrNull()
                    val fallbackTitle = firstSong?.title ?: "Unknown"
                    val fallbackArtist = firstSong?.artist ?: "Unknown"
                    Log.d("MusicService", "ACTION_START_RADIO triggered for: $fallbackTitle - $fallbackArtist")
                    executeRadioFetch(fallbackTitle, fallbackArtist, clearQueue = true)
                } catch (e: Exception) {
                    Log.e("MusicService", "Radio error", e)
                }
            }
            return
        }

        Log.d("MusicService", "ACTION_START_RADIO triggered for: $title - $artist")
        scope.launch(Dispatchers.IO) {
            executeRadioFetch(title, artist, clearQueue = true)
        }
    }

    private fun playFromSearchQuery(query: String) {
        try {
            NewPipe.init(AppDownloader(), Localization("US", "en"))
        } catch (e: Exception) {}

        scope.launch(Dispatchers.IO) {
            try {
                val repository = (application as MusicApplication).repository
                val allSongs = repository.getSongs()
                val lowerQuery = query.lowercase().trim()

                val matchedSongs = allSongs.filter { song ->
                    song.title.lowercase().contains(lowerQuery) ||
                    song.artist.lowercase().contains(lowerQuery) ||
                    song.album.lowercase().contains(lowerQuery)
                }

                if (matchedSongs.isNotEmpty()) {
                    val mediaItems = matchedSongs.map { song ->
                        androidx.media3.common.MediaItem.Builder()
                            .setMediaId("SONG_${song.id}")
                            .setUri(song.uri)
                            .setMediaMetadata(
                                androidx.media3.common.MediaMetadata.Builder()
                                    .setTitle(song.title)
                                    .setArtist(song.artist)
                                    .setAlbumTitle(song.album)
                                    .setIsBrowsable(false)
                                    .setIsPlayable(true)
                                    .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                                    .build()
                            )
                            .build()
                    }

                    withContext(Dispatchers.Main) {
                        exoPlayer.setMediaItems(mediaItems)
                        exoPlayer.prepare()
                        exoPlayer.play()
                    }

                    val lastSong = matchedSongs.last()
                    executeRadioFetch(lastSong.title, lastSong.artist, clearQueue = false)
                } else {
                    executeRadioFetchForQuery(query, clearQueue = true)
                }
            } catch (e: Exception) {
                Log.e("MusicService", "Play from search error for query: $query", e)
                executeRadioFetchForQuery(query, clearQueue = true)
            }
        }
    }

    private suspend fun executeRadioFetchForQuery(query: String, clearQueue: Boolean) {
        try {
            val youtube = ServiceList.YouTube
            val searchExtractor = youtube.getSearchExtractor(query)
            searchExtractor.fetchPage()
            val result = searchExtractor.initialPage.items.filterIsInstance<StreamInfoItem>().firstOrNull()
            if (result != null) {
                executeRadioFetch(result.name, result.uploaderName ?: "Unknown", clearQueue)
            }
        } catch (e: Exception) {
            Log.e("MusicService", "Radio fetch for query error: $query", e)
        }
    }

    private suspend fun executeRadioFetch(title: String, artist: String, clearQueue: Boolean) {
        if (isFetchingRadio) return
        isFetchingRadio = true
        try {
            val youtube = ServiceList.YouTube
            val queries = mutableListOf<String>()
            queries.add("$title $artist")
            if (artist.isNotBlank() && !artist.equals("Unknown", ignoreCase = true) && !artist.equals("Unknown Artist", ignoreCase = true)) {
                queries.add("$artist top tracks")
                queries.add(artist)
            }
            if (title.isNotBlank()) {
                queries.add(title)
            }

            val itemsToProcess = mutableListOf<StreamInfoItem>()
            var result: StreamInfoItem?

            for (query in queries) {
                try {
                    val searchExtractor = youtube.getSearchExtractor(query)
                    searchExtractor.fetchPage()
                    val candidates = searchExtractor.initialPage.items.filterIsInstance<StreamInfoItem>()
                    result = candidates.firstOrNull()
                    val radioTargetUrl = result?.url ?: continue

                    val fullRadioUrl = if (radioTargetUrl.startsWith("/")) "https://www.youtube.com$radioTargetUrl" else radioTargetUrl
                    val streamExtractor = youtube.getStreamExtractor(fullRadioUrl)
                    streamExtractor.fetchPage()

                    result.let { itemsToProcess.add(it) }
                    streamExtractor.relatedItems?.items?.filterIsInstance<StreamInfoItem>()?.let {
                        itemsToProcess.addAll(it)
                    }

                    if (itemsToProcess.isNotEmpty()) break
                } catch (e: Exception) {
                    Log.e("MusicService", "Failed query: $query", e)
                }
            }

            val normTitle = normalizeStr(title)
            val normArtist = normalizeStr(artist)
            val filteredItems = itemsToProcess.filter { item ->
                val itemNormTitle = normalizeStr(item.name)
                val isSame = (normTitle.isNotEmpty() && itemNormTitle.contains(normTitle)) ||
                             (normArtist.isNotEmpty() && normTitle.isNotEmpty() && itemNormTitle.contains(normArtist))
                !isSame
            }.ifEmpty { itemsToProcess }

            if (filteredItems.isEmpty()) {
                Log.w("MusicService", "executeRadioFetch: No radio items found for $title - $artist")
                return
            }

            val mediaItems = mutableListOf<androidx.media3.common.MediaItem>()
            val initialBatch = filteredItems.take(3)
            for (item in initialBatch) {
                val watchUrl = if (item.url.startsWith("/")) "https://www.youtube.com${item.url}" else item.url
                val resolved = resolveStreamUrl(watchUrl)
                if (resolved != null) {
                    val trackMetadata = androidx.media3.common.MediaMetadata.Builder()
                        .setTitle(item.name)
                        .setArtist(item.uploaderName)
                        .setArtworkUri(resolved.artworkUrl?.let { Uri.parse(it) } ?: item.thumbnails?.firstOrNull()?.url?.let { Uri.parse(it) })
                        .setIsBrowsable(false)
                        .setIsPlayable(true)
                        .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                        .build()

                    val mediaItem = androidx.media3.common.MediaItem.Builder()
                        .setMediaId("yt_radio_${item.url.hashCode()}")
                        .setUri(Uri.parse(resolved.url))
                        .apply { resolved.mimeType?.let { setMimeType(it) } }
                        .setMediaMetadata(trackMetadata)
                        .build()
                    mediaItems.add(mediaItem)
                }
            }

            for (item in filteredItems.drop(3)) {
                val watchUrl = if (item.url.startsWith("/")) "https://www.youtube.com${item.url}" else item.url
                val extras = Bundle().apply {
                    putString("watch_url", watchUrl)
                }
                val trackMetadata = androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(item.name)
                    .setArtist(item.uploaderName)
                    .setArtworkUri(item.thumbnails?.firstOrNull()?.url?.let { Uri.parse(it) })
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                    .setExtras(extras)
                    .build()

                val mediaItem = androidx.media3.common.MediaItem.Builder()
                    .setMediaId("yt_radio_${item.url.hashCode()}")
                    .setUri(Uri.parse(watchUrl))
                    .setMediaMetadata(trackMetadata)
                    .build()
                mediaItems.add(mediaItem)
            }

            if (mediaItems.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    if (clearQueue) {
                        exoPlayer.setMediaItems(mediaItems)
                        exoPlayer.prepare()
                        exoPlayer.play()
                    } else {
                        exoPlayer.addMediaItems(mediaItems)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("MusicService", "Radio error", e)
        } finally {
            isFetchingRadio = false
        }
    }

    override fun onCreate() {
        super.onCreate()

        try {
            NewPipe.init(AppDownloader(), Localization("US", "en"))
        } catch (e: Exception) {}

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

        val defaultMediaSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(this)
        val customMediaSourceFactory = object : androidx.media3.exoplayer.source.MediaSource.Factory {
            override fun setDrmSessionManagerProvider(drmSessionManagerProvider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider): androidx.media3.exoplayer.source.MediaSource.Factory {
                defaultMediaSourceFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
                return this
            }

            override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy): androidx.media3.exoplayer.source.MediaSource.Factory {
                defaultMediaSourceFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                return this
            }

            override fun getSupportedTypes(): IntArray {
                return defaultMediaSourceFactory.supportedTypes
            }

            override fun createMediaSource(mediaItem: androidx.media3.common.MediaItem): androidx.media3.exoplayer.source.MediaSource {
                val audioUrl = mediaItem.mediaMetadata.extras?.getString("audio_url")
                if (audioUrl != null) {
                    val videoSource = defaultMediaSourceFactory.createMediaSource(mediaItem)
                    val audioMediaItem = mediaItem.buildUpon().setUri(Uri.parse(audioUrl)).build()
                    val audioSource = defaultMediaSourceFactory.createMediaSource(audioMediaItem)
                    return androidx.media3.exoplayer.source.MergingMediaSource(videoSource, audioSource)
                }
                return defaultMediaSourceFactory.createMediaSource(mediaItem)
            }
        }

        exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(customMediaSourceFactory)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build().apply {
                volume = 1.0f
            }
        
        var consecutiveRadioErrors = 0
        var lastErrorTimeMs = 0L

        exoPlayer.addListener(object : Player.Listener {
            override fun onMediaMetadataChanged(mediaMetadata: androidx.media3.common.MediaMetadata) {
                updateWidget()
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updateWidget()
                if (isPlaying) {
                    consecutiveRadioErrors = 0
                    if (equalizer == null) {
                        initAudioEffects(exoPlayer.audioSessionId)
                    }
                }
            }
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                currentTrackGain = mediaItem?.mediaMetadata?.extras?.getFloat("track_gain") ?: 0f
                if (exoPlayer.isPlaying) {
                    fadeVolume(1.0f, 400)
                } else {
                    applyReplayGain()
                }

                val currentIndex = exoPlayer.currentMediaItemIndex

                // Auto-extend radio queue when within 2 items of the end
                if (mediaItem?.mediaId?.startsWith("yt_radio_") == true && currentIndex >= exoPlayer.mediaItemCount - 2) {
                    val title = mediaItem.mediaMetadata.title?.toString()
                    val artist = mediaItem.mediaMetadata.artist?.toString()
                    if (!title.isNullOrEmpty() && !artist.isNullOrEmpty()) {
                        scope.launch(Dispatchers.IO) {
                            executeRadioFetch(title, artist, clearQueue = false)
                        }
                    }
                }

                // Asynchronously pre-resolve next 2 upcoming unresolved items
                for (offset in 1..2) {
                    val targetIndex = currentIndex + offset
                    if (targetIndex < exoPlayer.mediaItemCount) {
                        val upcomingItem = exoPlayer.getMediaItemAt(targetIndex)
                        val watchUrl = upcomingItem.mediaMetadata.extras?.getString("watch_url")
                        if (upcomingItem.mediaId.startsWith("yt_radio_") && !watchUrl.isNullOrEmpty()) {
                            scope.launch(Dispatchers.IO) {
                                val resolved = resolveStreamUrl(watchUrl)
                                if (resolved != null) {
                                    withContext(Dispatchers.Main) {
                                        if (targetIndex < exoPlayer.mediaItemCount && exoPlayer.getMediaItemAt(targetIndex).mediaId == upcomingItem.mediaId) {
                                            val updatedMetadata = upcomingItem.mediaMetadata.buildUpon()
                                                .setArtworkUri(resolved.artworkUrl?.let { Uri.parse(it) } ?: upcomingItem.mediaMetadata.artworkUri)
                                                .setExtras(Bundle(upcomingItem.mediaMetadata.extras).apply { remove("watch_url") })
                                                .build()

                                            val updatedItem = upcomingItem.buildUpon()
                                                .setUri(Uri.parse(resolved.url))
                                                .apply { resolved.mimeType?.let { setMimeType(it) } }
                                                .setMediaMetadata(updatedMetadata)
                                                .build()

                                            exoPlayer.replaceMediaItem(targetIndex, updatedItem)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Also resolve current item if it still has watch_url
                val currentWatchUrl = mediaItem?.mediaMetadata?.extras?.getString("watch_url")
                if (mediaItem?.mediaId?.startsWith("yt_radio_") == true && !currentWatchUrl.isNullOrEmpty()) {
                    scope.launch(Dispatchers.IO) {
                        val resolved = resolveStreamUrl(currentWatchUrl)
                        if (resolved != null) {
                            withContext(Dispatchers.Main) {
                                if (currentIndex < exoPlayer.mediaItemCount && exoPlayer.getMediaItemAt(currentIndex).mediaId == mediaItem.mediaId) {
                                    val updatedMetadata = mediaItem.mediaMetadata.buildUpon()
                                        .setArtworkUri(resolved.artworkUrl?.let { Uri.parse(it) } ?: mediaItem.mediaMetadata.artworkUri)
                                        .setExtras(Bundle(mediaItem.mediaMetadata.extras).apply { remove("watch_url") })
                                        .build()

                                    val updatedItem = mediaItem.buildUpon()
                                        .setUri(Uri.parse(resolved.url))
                                        .apply { resolved.mimeType?.let { setMimeType(it) } }
                                        .setMediaMetadata(updatedMetadata)
                                        .build()

                                    exoPlayer.replaceMediaItem(currentIndex, updatedItem)
                                    exoPlayer.prepare()
                                    exoPlayer.play()
                                }
                            }
                        }
                    }
                }
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                Log.e("MusicService", "Player error encountered: ${error.message}", error)
                val now = System.currentTimeMillis()
                if (now - lastErrorTimeMs < 1500) {
                    return
                }
                lastErrorTimeMs = now

                val currentItem = exoPlayer.currentMediaItem
                if (currentItem?.mediaId?.startsWith("yt_radio_") == true || exoPlayer.hasNextMediaItem()) {
                    consecutiveRadioErrors++
                    if (consecutiveRadioErrors <= 3 && exoPlayer.hasNextMediaItem()) {
                        Log.w("MusicService", "Auto-skipping broken track due to error (attempt $consecutiveRadioErrors/3)")
                        exoPlayer.seekToNextMediaItem()
                        exoPlayer.prepare()
                        exoPlayer.play()
                    } else {
                        Log.e("MusicService", "Max consecutive errors reached. Stopping playback.")
                        consecutiveRadioErrors = 0
                    }
                }
            }
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                initAudioEffects(audioSessionId)
            }
        })

        scope.launch {
            while (true) {
                delay(200)
                try {
                    if (exoPlayer.isPlaying && exoPlayer.duration > 0 && crossfadeDurationMs > 0) {
                        val remainingMs = exoPlayer.duration - exoPlayer.currentPosition
                        if (remainingMs in 1..crossfadeDurationMs && exoPlayer.volume == 1.0f) {
                            fadeVolume(0.0f, crossfadeDurationMs - 200)
                        }
                    }
                } catch (e: Exception) {}
            }
        }

        val sessionActivityPendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, com.steel101.musicplayer.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val repository = (application as MusicApplication).repository

        val libraryCallback = object : MediaLibrarySession.Callback {
            override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                val connectionResult = super.onConnect(session, controller)
                val sessionCommands = connectionResult.availableSessionCommands.buildUpon()
                    .add(ACTION_START_RADIO)
                    .add(SessionCommand(SessionCommand.COMMAND_CODE_LIBRARY_SEARCH))
                    .add(SessionCommand(SessionCommand.COMMAND_CODE_LIBRARY_GET_SEARCH_RESULT))
                    .add(SessionCommand("SET_EQ_ENABLED", Bundle.EMPTY))
                    .add(SessionCommand("SET_EQ_BAND", Bundle.EMPTY))
                    .add(SessionCommand("SET_BASS_BOOST", Bundle.EMPTY))
                    .add(SessionCommand("SET_VIRTUALIZER", Bundle.EMPTY))
                    .add(SessionCommand("SET_CROSSFADE", Bundle.EMPTY))
                    .add(SessionCommand("SET_LIMITER_ENABLED", Bundle.EMPTY))
                    .add(SessionCommand("SET_SKIP_SILENCE_ENABLED", Bundle.EMPTY))
                    .add(SessionCommand("SET_GAPLESS_ENABLED", Bundle.EMPTY))
                    .add(SessionCommand("SET_REVERB_PRESET", Bundle.EMPTY))
                    .add(SessionCommand("SET_REPLAYGAIN_ENABLED", Bundle.EMPTY))
                    .add(SessionCommand("SET_PLAYBACK_SPEED", Bundle.EMPTY))
                    .add(SessionCommand("SET_PLAYBACK_PITCH", Bundle.EMPTY))
                    .add(SessionCommand("GET_AUDIO_SESSION_ID", Bundle.EMPTY))
                    .build()

                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setAvailablePlayerCommands(connectionResult.availablePlayerCommands)
                    .build()
            }

            override fun onGetLibraryRoot(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<androidx.media3.common.MediaItem>> {
                val rootMetadata = androidx.media3.common.MediaMetadata.Builder()
                    .setTitle("Music Player")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .build()
                val rootItem = androidx.media3.common.MediaItem.Builder()
                    .setMediaId("ROOT")
                    .setMediaMetadata(rootMetadata)
                    .build()
                return Futures.immediateFuture(LibraryResult.ofItem(rootItem, params))
            }

            override fun onSearch(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                playFromSearchQuery(query)
                return Futures.immediateFuture(LibraryResult.ofVoid())
            }

            override fun onGetSearchResult(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>> {
                val settableFuture = com.google.common.util.concurrent.SettableFuture.create<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>>()
                scope.launch(Dispatchers.IO) {
                    val allSongs = repository.getSongs()
                    val lowerQuery = query.lowercase().trim()
                    val matchedSongs = allSongs.filter { song ->
                        song.title.lowercase().contains(lowerQuery) ||
                        song.artist.lowercase().contains(lowerQuery) ||
                        song.album.lowercase().contains(lowerQuery)
                    }.take(20)

                    val items = matchedSongs.map { song ->
                        androidx.media3.common.MediaItem.Builder()
                            .setMediaId("SONG_${song.id}")
                            .setUri(song.uri)
                            .setMediaMetadata(
                                androidx.media3.common.MediaMetadata.Builder()
                                    .setTitle(song.title)
                                    .setArtist(song.artist)
                                    .setAlbumTitle(song.album)
                                    .setIsBrowsable(false)
                                    .setIsPlayable(true)
                                    .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                                    .build()
                            )
                            .build()
                    }
                    settableFuture.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                }
                return settableFuture
            }

            override fun onGetChildren(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>> {
                when (parentId) {
                    "ROOT" -> {
                        val items = ImmutableList.of(
                            androidx.media3.common.MediaItem.Builder()
                                .setMediaId("ALL_SONGS")
                                .setMediaMetadata(
                                    androidx.media3.common.MediaMetadata.Builder()
                                        .setTitle("All Songs")
                                        .setIsBrowsable(true)
                                        .setIsPlayable(false)
                                        .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                                        .build()
                                ).build(),
                            androidx.media3.common.MediaItem.Builder()
                                .setMediaId("ARTISTS")
                                .setMediaMetadata(
                                    androidx.media3.common.MediaMetadata.Builder()
                                        .setTitle("Artists")
                                        .setIsBrowsable(true)
                                        .setIsPlayable(false)
                                        .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS)
                                        .build()
                                ).build(),
                            androidx.media3.common.MediaItem.Builder()
                                .setMediaId("ALBUMS")
                                .setMediaMetadata(
                                    androidx.media3.common.MediaMetadata.Builder()
                                        .setTitle("Albums")
                                        .setIsBrowsable(true)
                                        .setIsPlayable(false)
                                        .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS)
                                        .build()
                                ).build(),
                            androidx.media3.common.MediaItem.Builder()
                                .setMediaId("GENRES")
                                .setMediaMetadata(
                                    androidx.media3.common.MediaMetadata.Builder()
                                        .setTitle("Genres")
                                        .setIsBrowsable(true)
                                        .setIsPlayable(false)
                                        .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_GENRES)
                                        .build()
                                ).build(),
                            androidx.media3.common.MediaItem.Builder()
                                .setMediaId("PLAYLISTS")
                                .setMediaMetadata(
                                    androidx.media3.common.MediaMetadata.Builder()
                                        .setTitle("Playlists")
                                        .setIsBrowsable(true)
                                        .setIsPlayable(false)
                                        .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
                                        .build()
                                ).build(),
                            androidx.media3.common.MediaItem.Builder()
                                .setMediaId("RECENTLY_PLAYED")
                                .setMediaMetadata(
                                    androidx.media3.common.MediaMetadata.Builder()
                                        .setTitle("Recently Played")
                                        .setIsBrowsable(true)
                                        .setIsPlayable(false)
                                        .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
                                        .build()
                                ).build(),
                            androidx.media3.common.MediaItem.Builder()
                                .setMediaId("MOST_PLAYED")
                                .setMediaMetadata(
                                    androidx.media3.common.MediaMetadata.Builder()
                                        .setTitle("Most Played")
                                        .setIsBrowsable(true)
                                        .setIsPlayable(false)
                                        .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
                                        .build()
                                ).build()
                        )
                        return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
                    }
                    "RECENTLY_PLAYED" -> {
                        val settableFuture = com.google.common.util.concurrent.SettableFuture.create<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>>()
                        scope.launch {
                            val songs = repository.getSongs().filter { it.lastPlayed > 0 }.sortedByDescending { it.lastPlayed }.take(25)
                            val items = songs.map { song ->
                                androidx.media3.common.MediaItem.Builder()
                                    .setMediaId("SONG_${song.id}")
                                    .setUri(song.uri)
                                    .setMediaMetadata(
                                        androidx.media3.common.MediaMetadata.Builder()
                                            .setTitle(song.title)
                                            .setArtist(song.artist)
                                            .setAlbumTitle(song.album)
                                            .setIsBrowsable(false)
                                            .setIsPlayable(true)
                                            .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                                            .build()
                                    )
                                    .build()
                            }
                            settableFuture.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                        }
                        return settableFuture
                    }
                    "MOST_PLAYED" -> {
                        val settableFuture = com.google.common.util.concurrent.SettableFuture.create<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>>()
                        scope.launch {
                            val songs = repository.getSongs().filter { it.playCount > 0 }.sortedByDescending { it.playCount }.take(25)
                            val items = songs.map { song ->
                                androidx.media3.common.MediaItem.Builder()
                                    .setMediaId("SONG_${song.id}")
                                    .setUri(song.uri)
                                    .setMediaMetadata(
                                        androidx.media3.common.MediaMetadata.Builder()
                                            .setTitle(song.title)
                                            .setArtist(song.artist)
                                            .setAlbumTitle(song.album)
                                            .setIsBrowsable(false)
                                            .setIsPlayable(true)
                                            .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                                            .build()
                                    )
                                    .build()
                            }
                            settableFuture.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                        }
                        return settableFuture
                    }
                    "ALL_SONGS" -> {
                        val settableFuture = com.google.common.util.concurrent.SettableFuture.create<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>>()
                        scope.launch {
                            val songs = repository.getSongs()
                            val items = songs.map { song ->
                                androidx.media3.common.MediaItem.Builder()
                                    .setMediaId("SONG_${song.id}")
                                    .setUri(song.uri)
                                    .setMediaMetadata(
                                        androidx.media3.common.MediaMetadata.Builder()
                                            .setTitle(song.title)
                                            .setArtist(song.artist)
                                            .setAlbumTitle(song.album)
                                            .setIsBrowsable(false)
                                            .setIsPlayable(true)
                                            .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                                            .build()
                                    )
                                    .build()
                            }
                            settableFuture.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                        }
                        return settableFuture
                    }
                    "ARTISTS" -> {
                        val settableFuture = com.google.common.util.concurrent.SettableFuture.create<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>>()
                        scope.launch {
                            val songs = repository.getSongs()
                            val artists = songs.map { it.artist }.distinct().sorted()
                            val items = artists.map { artist ->
                                androidx.media3.common.MediaItem.Builder()
                                    .setMediaId("ARTIST_$artist")
                                    .setMediaMetadata(
                                        androidx.media3.common.MediaMetadata.Builder()
                                            .setTitle(artist)
                                            .setIsBrowsable(true)
                                            .setIsPlayable(false)
                                            .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                                            .build()
                                    ).build()
                            }
                            settableFuture.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                        }
                        return settableFuture
                    }
                    "ALBUMS" -> {
                        val settableFuture = com.google.common.util.concurrent.SettableFuture.create<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>>()
                        scope.launch {
                            val songs = repository.getSongs()
                            val albums = songs.map { it.album }.distinct().sorted()
                            val items = albums.map { album ->
                                androidx.media3.common.MediaItem.Builder()
                                    .setMediaId("ALBUM_$album")
                                    .setMediaMetadata(
                                        androidx.media3.common.MediaMetadata.Builder()
                                            .setTitle(album)
                                            .setIsBrowsable(true)
                                            .setIsPlayable(false)
                                            .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                                            .build()
                                    ).build()
                            }
                            settableFuture.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                        }
                        return settableFuture
                    }
                    "GENRES" -> {
                        val settableFuture = com.google.common.util.concurrent.SettableFuture.create<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>>()
                        scope.launch {
                            val songs = repository.getSongs()
                            val genres = songs.map { it.genre ?: "Unknown" }.distinct().sorted()
                            val items = genres.map { genre ->
                                androidx.media3.common.MediaItem.Builder()
                                    .setMediaId("GENRE_$genre")
                                    .setMediaMetadata(
                                        androidx.media3.common.MediaMetadata.Builder()
                                            .setTitle(genre)
                                            .setIsBrowsable(true)
                                            .setIsPlayable(false)
                                            .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                                            .build()
                                    ).build()
                            }
                            settableFuture.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                        }
                        return settableFuture
                    }
                    "PLAYLISTS" -> {
                        val settableFuture = com.google.common.util.concurrent.SettableFuture.create<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>>()
                        scope.launch {
                            val playlists = repository.getPlaylists()
                            val items = playlists.map { playlist ->
                                androidx.media3.common.MediaItem.Builder()
                                    .setMediaId("PLAYLIST_${playlist.id}")
                                    .setMediaMetadata(
                                        androidx.media3.common.MediaMetadata.Builder()
                                            .setTitle(playlist.name)
                                            .setIsBrowsable(true)
                                            .setIsPlayable(false)
                                            .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                                            .build()
                                    ).build()
                            }
                            settableFuture.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                        }
                        return settableFuture
                    }
                    else -> {
                        if (parentId.startsWith("ARTIST_")) {
                            val artist = parentId.removePrefix("ARTIST_")
                            val settableFuture = com.google.common.util.concurrent.SettableFuture.create<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>>()
                            scope.launch {
                                val songs = repository.getSongs().filter { it.artist == artist }
                                val items = songs.map { song ->
                                    androidx.media3.common.MediaItem.Builder()
                                        .setMediaId("SONG_${song.id}")
                                        .setUri(song.uri)
                                        .setMediaMetadata(
                                            androidx.media3.common.MediaMetadata.Builder()
                                                .setTitle(song.title)
                                                .setArtist(song.artist)
                                                .setAlbumTitle(song.album)
                                                .setIsBrowsable(false)
                                                .setIsPlayable(true)
                                                .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                                                .build()
                                        ).build()
                                }
                                settableFuture.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                            }
                            return settableFuture
                        } else if (parentId.startsWith("ALBUM_")) {
                            val album = parentId.removePrefix("ALBUM_")
                            val settableFuture = com.google.common.util.concurrent.SettableFuture.create<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>>()
                            scope.launch {
                                val songs = repository.getSongs().filter { it.album == album }
                                val items = songs.map { song ->
                                    androidx.media3.common.MediaItem.Builder()
                                        .setMediaId("SONG_${song.id}")
                                        .setUri(song.uri)
                                        .setMediaMetadata(
                                            androidx.media3.common.MediaMetadata.Builder()
                                                .setTitle(song.title)
                                                .setArtist(song.artist)
                                                .setAlbumTitle(song.album)
                                                .setIsBrowsable(false)
                                                .setIsPlayable(true)
                                                .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                                                .build()
                                        ).build()
                                }
                                settableFuture.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                            }
                            return settableFuture
                        } else if (parentId.startsWith("GENRE_")) {
                            val genre = parentId.removePrefix("GENRE_")
                            val settableFuture = com.google.common.util.concurrent.SettableFuture.create<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>>()
                            scope.launch {
                                val songs = repository.getSongs().filter { (it.genre ?: "Unknown") == genre }
                                val items = songs.map { song ->
                                    androidx.media3.common.MediaItem.Builder()
                                        .setMediaId("SONG_${song.id}")
                                        .setUri(song.uri)
                                        .setMediaMetadata(
                                            androidx.media3.common.MediaMetadata.Builder()
                                                .setTitle(song.title)
                                                .setArtist(song.artist)
                                                .setAlbumTitle(song.album)
                                                .setIsBrowsable(false)
                                                .setIsPlayable(true)
                                                .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                                                .build()
                                        ).build()
                                }
                                settableFuture.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                            }
                            return settableFuture
                        } else if (parentId.startsWith("PLAYLIST_")) {
                            val playlistId = parentId.removePrefix("PLAYLIST_").toLongOrNull() ?: -1L
                            val settableFuture = com.google.common.util.concurrent.SettableFuture.create<LibraryResult<ImmutableList<androidx.media3.common.MediaItem>>>()
                            scope.launch {
                                val songPaths = repository.getSongsInPlaylist(playlistId)
                                val songs = repository.getSongs().filter { it.path in songPaths }
                                val items = songs.map { song ->
                                    androidx.media3.common.MediaItem.Builder()
                                        .setMediaId("SONG_${song.id}")
                                        .setUri(song.uri)
                                        .setMediaMetadata(
                                            androidx.media3.common.MediaMetadata.Builder()
                                                .setTitle(song.title)
                                                .setArtist(song.artist)
                                                .setAlbumTitle(song.album)
                                                .setIsBrowsable(false)
                                                .setIsPlayable(true)
                                                .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                                                .build()
                                        ).build()
                                }
                                settableFuture.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
                            }
                            return settableFuture
                        } else {
                            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(), params))
                        }
                    }
                }
            }

            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<androidx.media3.common.MediaItem>,
                startIndex: Int,
                startPositionMs: Long
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                val shouldPassThrough = controller.packageName == packageName ||
                    mediaItems.any { it.localConfiguration?.uri != null || !it.mediaId.startsWith("SONG_") || it.mediaId.startsWith("yt_radio_") }

                if (shouldPassThrough) {
                    return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
                }

                val firstItem = mediaItems.firstOrNull()
                val tappedSongId = firstItem?.mediaId?.let { mediaId ->
                    if (mediaId.startsWith("SONG_")) {
                        mediaId.removePrefix("SONG_").toLongOrNull()
                    } else {
                        mediaId.toLongOrNull()
                    }
                }

                if (mediaItems.size == 1 && tappedSongId != null) {
                    val settableFuture = com.google.common.util.concurrent.SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                    scope.launch {
                        val songs = repository.getSongs()
                        val resolvedAllSongs = songs.map { song ->
                            androidx.media3.common.MediaItem.Builder()
                                .setMediaId("SONG_${song.id}")
                                .setUri(song.uri)
                                .setMediaMetadata(
                                    androidx.media3.common.MediaMetadata.Builder()
                                        .setTitle(song.title)
                                        .setArtist(song.artist)
                                        .setAlbumTitle(song.album)
                                        .setIsBrowsable(false)
                                        .setIsPlayable(true)
                                        .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                                        .build()
                                )
                                .build()
                        }
                        val tappedIndex = songs.indexOfFirst { it.id == tappedSongId }.let { if (it == -1) 0 else it }
                        settableFuture.set(MediaSession.MediaItemsWithStartPosition(resolvedAllSongs, tappedIndex, 0L))
                    }
                    return settableFuture
                }

                return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            }

            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: List<androidx.media3.common.MediaItem>
            ): ListenableFuture<List<androidx.media3.common.MediaItem>> {
                val shouldPassThrough = controller.packageName == packageName ||
                    mediaItems.any { it.localConfiguration?.uri != null || !it.mediaId.startsWith("SONG_") || it.mediaId.startsWith("yt_radio_") }

                if (shouldPassThrough) {
                    return super.onAddMediaItems(mediaSession, controller, mediaItems)
                }

                val settableFuture = com.google.common.util.concurrent.SettableFuture.create<List<androidx.media3.common.MediaItem>>()
                scope.launch {
                    val allSongs = repository.getSongs()
                    val updatedItems = mediaItems.map { item ->
                        val songId = if (item.mediaId.startsWith("SONG_")) {
                            item.mediaId.removePrefix("SONG_").toLongOrNull()
                        } else {
                            item.mediaId.toLongOrNull()
                        }
                        val song = songId?.let { id -> allSongs.find { it.id == id } }
                        if (song != null && (item.localConfiguration?.uri == null || item.mediaMetadata.title == null)) {
                            item.buildUpon()
                                .setUri(song.uri)
                                .setMediaMetadata(
                                    androidx.media3.common.MediaMetadata.Builder()
                                        .setTitle(song.title)
                                        .setArtist(song.artist)
                                        .setAlbumTitle(song.album)
                                        .setIsBrowsable(false)
                                        .setIsPlayable(true)
                                        .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                                        .build()
                                )
                                .build()
                        } else {
                            item
                        }
                    }
                    settableFuture.set(updatedItems)
                }
                return settableFuture
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                when (customCommand.customAction) {
                    "ACTION_START_RADIO" -> {
                        startRadioForCurrentTrack()
                    }
                    "SET_EQ_ENABLED" -> {
                        isEqEnabled = args.getBoolean("enabled")
                        applyAllSettings()
                    }
                    "SET_EQ_BAND" -> {
                        val band = args.getInt("band")
                        val level = args.getInt("level")
                        eqBands[band] = level
                        try {
                            equalizer?.setBandLevel(band.toShort(), level.toShort())
                        } catch (e: Exception) { Log.e("MusicService", "Error setting EQ band", e) }
                    }
                    "SET_BASS_BOOST" -> {
                        val strength = args.getInt("strength")
                        bassBoostStrength = strength
                        try {
                            bassBoost?.setStrength(strength.toShort())
                        } catch (e: Exception) { Log.e("MusicService", "Error setting Bass Boost", e) }
                    }
                    "SET_VIRTUALIZER" -> {
                        val strength = args.getInt("strength")
                        virtualizerStrength = strength
                        try {
                            virtualizer?.setStrength(strength.toShort())
                        } catch (e: Exception) { Log.e("MusicService", "Error setting Virtualizer", e) }
                    }
                    "SET_CROSSFADE" -> {
                        val duration = args.getInt("duration")
                        crossfadeDurationMs = duration.toLong() * 1000
                    }
                    "SET_LIMITER_ENABLED" -> {
                        limiterEnabled = args.getBoolean("enabled")
                        dynamicsProcessing?.enabled = isEqEnabled && limiterEnabled
                    }
                    "SET_SKIP_SILENCE_ENABLED" -> {
                        skipSilenceEnabled = args.getBoolean("enabled")
                        exoPlayer.skipSilenceEnabled = skipSilenceEnabled
                    }
                    "SET_GAPLESS_ENABLED" -> {
                        val enabled = args.getBoolean("enabled")
                        exoPlayer.pauseAtEndOfMediaItems = !enabled
                    }
                    "SET_REVERB_PRESET" -> {
                        val preset = args.getInt("preset")
                        reverbPreset = preset
                        try {
                            presetReverb?.setPreset(preset.toShort())
                        } catch (e: Exception) { Log.e("MusicService", "Error setting Reverb", e) }
                    }
                    "SET_REPLAYGAIN_ENABLED" -> {
                        isReplayGainEnabled = args.getBoolean("enabled")
                        applyReplayGain()
                    }
                    "SET_BIT_PERFECT_ENABLED" -> {
                        isBitPerfectEnabled = args.getBoolean("enabled")
                        applyAllSettings()
                    }
                    "SET_PLAYBACK_SPEED" -> {
                        val speed = args.getFloat("speed")
                        exoPlayer.setPlaybackSpeed(speed)
                    }
                    "SET_PLAYBACK_PITCH" -> {
                        val pitch = args.getFloat("pitch")
                        exoPlayer.playbackParameters = androidx.media3.common.PlaybackParameters(exoPlayer.playbackParameters.speed, pitch)
                    }
                    "GET_AUDIO_SESSION_ID" -> {
                        val resultBundle = Bundle().apply {
                            putInt("audio_session_id", exoPlayer.audioSessionId)
                        }
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, resultBundle))
                    }
                    "FADE_OUT" -> {
                        val duration = args.getInt("duration")
                        fadeVolume(0.0f, duration.toLong())
                    }
                    "FADE_IN" -> {
                        val duration = args.getInt("duration")
                        fadeVolume(1.0f, duration.toLong())
                    }
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }

        mediaLibrarySession = MediaLibrarySession.Builder(this, exoPlayer, libraryCallback)
            .setSessionActivity(sessionActivityPendingIntent)
            .build()

        val radioButton = CommandButton.Builder()
            .setDisplayName("Start Radio")
            .setIconResId(com.steel101.musicplayer.R.drawable.ic_radio)
            .setSessionCommand(ACTION_START_RADIO)
            .setEnabled(true)
            .build()
        mediaLibrarySession?.setCustomLayout(listOf(radioButton))

        setupVolumeMemory()
    }

    private var currentDeviceId: String? = null
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            updateVolumeForCurrentDevice()
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            updateVolumeForCurrentDevice()
        }
    }

    private fun setupVolumeMemory() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
        updateVolumeForCurrentDevice()
    }

    private fun updateVolumeForCurrentDevice() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val device = devices.firstOrNull { it.isSink }
        val deviceId = device?.let { "${it.type}_${it.address}" } ?: "default"

        if (deviceId != currentDeviceId) {
            currentDeviceId?.let { oldId ->
                val sharedPrefs = getSharedPreferences("music_player_prefs", Context.MODE_PRIVATE)
                sharedPrefs.edit().putFloat("volume_$oldId", exoPlayer.volume).apply()
            }

            currentDeviceId = deviceId
            val sharedPrefs = getSharedPreferences("music_player_prefs", Context.MODE_PRIVATE)
            val savedVolume = sharedPrefs.getFloat("volume_$deviceId", 1.0f)
            fadeVolume(savedVolume, 500)
        }
    }

    private fun updateWidget() {
        val appWidgetManager = AppWidgetManager.getInstance(this)
        val componentName = ComponentName(this, MusicWidgetProvider::class.java)
        val appWidgetIds = appWidgetManager.getAppWidgetIds(componentName)
        val currentMediaItem = exoPlayer.currentMediaItem

        scope.launch {
            val artworkUri = currentMediaItem?.mediaMetadata?.artworkUri
            val bitmap = if (artworkUri != null) {
                try {
                    val loader = ImageLoader(this@MusicService)
                    val request = ImageRequest.Builder(this@MusicService)
                        .data(artworkUri)
                        .size(128, 128)
                        .build()
                    val result = loader.execute(request)
                    if (result is SuccessResult) {
                        (result.drawable as? BitmapDrawable)?.bitmap
                    } else null
                } catch (e: Exception) { null }
            } else null

            withContext(Dispatchers.Main) {
                for (appWidgetId in appWidgetIds) {
                    MusicWidgetProvider.updateAppWidget(
                        context = this@MusicService,
                        appWidgetManager = appWidgetManager,
                        appWidgetId = appWidgetId,
                        title = currentMediaItem?.mediaMetadata?.title?.toString(),
                        artist = currentMediaItem?.mediaMetadata?.artist?.toString(),
                        isPlaying = exoPlayer.isPlaying,
                        albumArt = bitmap
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        mediaLibrarySession?.run {
            player.release()
            release()
            mediaLibrarySession = null
        }
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!exoPlayer.isPlaying) {
            mediaLibrarySession?.run {
                player.stop()
                player.release()
                release()
                mediaLibrarySession = null
            }
            stopSelf()
        }
    }
}
