package com.steel101.musicplayer.ui

import android.content.ComponentName
import android.content.ContentUris
import android.content.Intent
import android.app.PendingIntent
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.session.SessionCommand
import androidx.palette.graphics.Palette
import com.steel101.musicplayer.data.MetadataCleaner
import com.steel101.musicplayer.data.MusicRepository
import com.steel101.musicplayer.data.Song
import com.steel101.musicplayer.data.PlaylistEntity
import com.steel101.musicplayer.data.SmartPlaylistEntity
import com.steel101.musicplayer.network.AudioDbService
import com.steel101.musicplayer.network.ItunesService
import com.steel101.musicplayer.network.LyricsService
import com.steel101.musicplayer.network.MusicBrainzService
import com.steel101.musicplayer.network.NeteaseService
import com.steel101.musicplayer.player.MusicService
import com.steel101.musicplayer.network.AcoustIdService
import com.geecko.fpcalc.FpCalc
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File

@OptIn(UnstableApi::class)
class MusicViewModel(
    private val repository: MusicRepository,
    private val context: Context
) : ViewModel() {

    private val _pendingWriteRequest = mutableStateOf<PendingIntent?>(null)
    val pendingWriteRequest: State<PendingIntent?> = _pendingWriteRequest

    private val _pendingDeleteRequest = mutableStateOf<PendingIntent?>(null)
    val pendingDeleteRequest: State<PendingIntent?> = _pendingDeleteRequest

    private var songToDelete: Song? = null

    fun consumePendingDeleteRequest() {
        _pendingDeleteRequest.value = null
    }

    private var lastFailedSong: Song? = null
    private var enrichmentJob: Job? = null

    fun consumePendingWriteRequest() {
        _pendingWriteRequest.value = null
    }

    fun retryLastTagWrite() {
        viewModelScope.launch {
            lastFailedSong?.let { performTagWrite(it) }
        }
    }

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _songs = MutableStateFlow<List<Song>>(emptyList())
    val songs: StateFlow<List<Song>> = _songs.asStateFlow()

    private val _selectedSongs = MutableStateFlow<Set<Long>>(emptySet())
    val selectedSongs: StateFlow<Set<Long>> = _selectedSongs.asStateFlow()

    private val _isSelectionMode = MutableStateFlow(false)
    val isSelectionMode: StateFlow<Boolean> = _isSelectionMode.asStateFlow()

    private val _isScanningGain = MutableStateFlow(false)
    val isScanningGain: StateFlow<Boolean> = _isScanningGain.asStateFlow()

    fun scanMissingReplayGain() {
        if (_isScanningGain.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _isScanningGain.value = true
            try {
                _songs.value.filter { it.trackGain == null }.forEach { song ->
                    val heuristicGain = if (song.duration > 300000) -2.5f else -1.5f
                    val updatedSong = song.copy(trackGain = heuristicGain)
                    repository.saveMetadata(updatedSong, isManual = false)
                    delay(100)
                }
                withContext(Dispatchers.Main) {
                    loadSongs()
                }
            } finally {
                _isScanningGain.value = false
            }
        }
    }

    fun toggleSongSelection(songId: Long) {
        val current = _selectedSongs.value.toMutableSet()
        if (current.contains(songId)) {
            current.remove(songId)
        } else {
            current.add(songId)
        }
        _selectedSongs.value = current
        _isSelectionMode.value = current.isNotEmpty()
    }

    fun clearSelection() {
        _selectedSongs.value = emptySet()
        _isSelectionMode.value = false
    }

    fun batchSetGenre(genre: String) {
        val ids = _selectedSongs.value
        viewModelScope.launch {
            _songs.value.filter { it.id in ids }.forEach { song ->
                val updatedSong = song.copy(genre = genre, manualOverride = true)
                repository.saveMetadata(updatedSong, isManual = true)
                performTagWrite(updatedSong)
            }
            clearSelection()
            loadSongs()
        }
    }

    fun batchDelete() {
        val ids = _selectedSongs.value
        viewModelScope.launch {
            _songs.value.filter { it.id in ids }.forEach { song ->
                deleteSong(song)
                delay(100)
            }
            clearSelection()
        }
    }

    private val sharedPrefs = context.getSharedPreferences("music_player_prefs", Context.MODE_PRIVATE)

    private val _isAppTranslationEnabled = MutableStateFlow(sharedPrefs.getBoolean("app_translation_enabled", true))
    val isAppTranslationEnabled: StateFlow<Boolean> = _isAppTranslationEnabled.asStateFlow()

    private val _uiTranslations = MutableStateFlow<Map<String, String>>(emptyMap())
    val uiTranslations: StateFlow<Map<String, String>> = _uiTranslations.asStateFlow()

    fun setAppTranslationEnabled(enabled: Boolean) {
        _isAppTranslationEnabled.value = enabled
        sharedPrefs.edit().putBoolean("app_translation_enabled", enabled).apply()
        if (enabled && _uiTranslations.value.isEmpty()) {
            translateAppStrings()
        }
    }

    fun translate(text: String): String {
        return if (_isAppTranslationEnabled.value) {
            _uiTranslations.value[text] ?: text
        } else {
            text
        }
    }

    private fun translateAppStrings() {
        if (!_isOnlineMode.value) return
        
        val stringsToTranslate = listOf(
            "Songs", "Artists", "Albums", "Genres", "Folders", "Decades", "Podcasts", "Favorites", 
            "Playlists", "Recently Played", "Most Played", "Recently Added", "Never Played", 
            "Forgotten Favorites", "Top Played", "Insights", "YouTube Search", "Discover", "Settings", "About",
            "All Songs", "Library", "Stats & History", "Library Insights", "Total Listening Time", 
            "Top Artist", "Top Genre", "Total Plays", "Forgotten Gem", "Top 5 Songs", "Up Next", 
            "Play Queue", "Appearance", "Grid Columns", "Audio", "Equalizer", "Silence Trimming", 
            "Gapless Playback", "ReplayGain", "Sleep Timer", "Online Features", "Auto-write to disk", 
            "Batch Fix Metadata (Auto)", "Playback", "Crossfade Duration", "Library Blacklist", 
            "Cache", "Clear Metadata Cache", "App Info", "About Music Player", "Version", 
            "Data Sources", "Open Source Libraries", "Project", "Source Code", 
            "Made with ❤️ by steel101", "Play All", "Shuffle", "Create New Playlist", 
            "New Playlist", "Playlist Name", "Create", "Cancel", "Delete", "Delete Song", 
            "Are you sure you want to delete", "Delete Playlist", "Edit Artist Image", 
            "Pick from Gallery", "OR", "Image URL", "Save URL", "Play Next", "Add to Queue", 
            "Go to Artist", "Go to Album", "Fix Metadata / Artwork", "Identify Song (AcoustID)", 
            "Set Artwork from Local / URL", "Set Genre", "Add to Playlist", "Delete from Device", 
            "Edit Song Artwork", "Edit Album Artwork", "Search YouTube", "Search title, artist, album...", 
            "Search Online", "Save Local", "Lyrics", "Edit Lyrics", "Share", "UP NEXT", "Time", 
            "STAMP [TIME]", "Save", "None", "Small Room", "Medium Room", "Large Room", "Medium Hall", 
            "Large Hall", "Plate", "Speed", "Pitch", "Reset Speed/Pitch", "Loudness Limiter", 
            "Prevent audio clipping", "Reverb Preset", "Select Preset", "Frequency Bands", 
            "Bass Boost", "Virtualizer", "Audio Enhancements", "Playback Control", "Master Effects",
            "Enable Master Effects", "Equalizer Presets", "Select Preset", "Audio Enhancements",
            "Playback Control", "Reset Speed/Pitch", "Loudness Limiter", "Prevent audio clipping",
            "Reverb Preset", "None", "Small Room", "Medium Room", "Large Room", "Medium Hall",
            "Large Hall", "Plate", "Speed", "Pitch", "Active", "remaining", "Stop", "5m", "15m", "30m", "60m",
            "Finish current song", "Wait for the currently playing song to end before stopping.",
            "Enable internet-reliant features", "Set how many items wide the Artists and Albums grids should be.",
            "Adjust frequency bands, bass boost, and virtualizer.", "Automatically skip silence at the start and end of tracks.",
            "Transition seamlessly between tracks.", "Normalize volume across tracks using metadata tags.",
            "View credits, used libraries, and data sources.", "Songs in these folders will be hidden from your library.",
            "Select Folder to Blacklist", "Clear Metadata Cache", "App UI Translation",
            "Automatically translate the app interface into your language using Google Translate.",
            "Stay Offline", "Enable Online Features", "Online Features",
            "This app can connect to the internet to fetch album art, lyrics, artist bios, and identify songs. Would you like to enable these features or stay offline?",
            "Biography", "Discography (Tap to see tracklist from MusicBrainz)", "Close", "Download from YouTube", "In Library", "Play Queue", "Artist", "Album", "Genre", "Playlist", "Library Insights", "Last played",
            "Vibe: Energetic", "Vibe: Chill", "Vibe: Party", "On Repeat", "The Time Machine", "New Discoveries", "Scan Missing Gain Tags",
            "Download Options", "Download", "WARNING: You are about to download this as a VIDEO file, not just a song. This will take more space.", "Started video download", "Music Video"
        )

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val targetLang = java.util.Locale.getDefault().language
                if (targetLang == "en") return@launch

                val textToTranslate = stringsToTranslate.joinToString(" ||| ")
                val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$targetLang&dt=t&q=${java.net.URLEncoder.encode(textToTranslate, "UTF-8")}"
                
                val request = okhttp3.Request.Builder().url(url).build()
                val client = okhttp3.OkHttpClient()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@launch
                    val body = response.body?.string() ?: return@launch
                    
                    val jsonArray = com.google.gson.JsonParser.parseString(body).asJsonArray
                    val translations = jsonArray.get(0).asJsonArray
                    val fullTranslatedText = StringBuilder()
                    for (i in 0 until translations.size()) {
                        fullTranslatedText.append(translations.get(i).asJsonArray.get(0).asString)
                    }
                    
                    val translatedParts = fullTranslatedText.toString().split(" ||| ")
                    
                    withContext(Dispatchers.Main) {
                        val newTranslations = mutableMapOf<String, String>()
                        stringsToTranslate.forEachIndexed { index, original ->
                            translatedParts.getOrNull(index)?.let { translated ->
                                newTranslations[original] = translated.trim()
                            }
                        }
                        _uiTranslations.value = newTranslations
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "App UI Translation failed", e)
            }
        }
    }

    private val _isOnlineMode = MutableStateFlow(sharedPrefs.getBoolean("online_mode", false))
    val isOnlineMode: StateFlow<Boolean> = _isOnlineMode.asStateFlow()

    private val _showOnlineOnboarding = MutableStateFlow(!sharedPrefs.contains("online_mode"))
    val showOnlineOnboarding: StateFlow<Boolean> = _showOnlineOnboarding.asStateFlow()

    fun setOnlineMode(enabled: Boolean) {
        _isOnlineMode.value = enabled
        sharedPrefs.edit().putBoolean("online_mode", enabled).apply()
        _showOnlineOnboarding.value = false
        if (enabled) {
            loadSongs()
            _currentSong.value?.let { fetchLyrics(it) }
            if (_isAppTranslationEnabled.value && _uiTranslations.value.isEmpty()) {
                translateAppStrings()
            }
        }
    }

    fun dismissOnlineOnboarding() {
        _showOnlineOnboarding.value = false
        if (!sharedPrefs.contains("online_mode")) {
            sharedPrefs.edit().putBoolean("online_mode", false).apply()
        }
    }

    private val _isAutoTagEnabled = MutableStateFlow(sharedPrefs.getBoolean("auto_tag_enabled", false))
    val isAutoTagEnabled: StateFlow<Boolean> = _isAutoTagEnabled.asStateFlow()

    private val _isRadioMode = MutableStateFlow(false)
    val isRadioMode: StateFlow<Boolean> = _isRadioMode.asStateFlow()
    private var radioUseMusicService: Boolean = false
    private var lastRadioVideoUrl: String? = null

    fun setAutoTagEnabled(enabled: Boolean) {
        _isAutoTagEnabled.value = enabled
        sharedPrefs.edit().putBoolean("auto_tag_enabled", enabled).apply()
        if (enabled) {
            loadSongs()
        }
    }

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    data class SelectionState(
        val view: View = View.SONGS,
        val artist: String? = null,
        val album: String? = null,
        val playlist: PlaylistEntity? = null,
        val genre: String? = null,
        val decade: Int? = null,
        val playlistPaths: List<String> = emptyList()
    )

    private val _selectionState = MutableStateFlow(SelectionState())
    val selectionState: StateFlow<SelectionState> = _selectionState.asStateFlow()

    val currentView = _selectionState.map { it.view }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), View.SONGS)
    val selectedArtist = _selectionState.map { it.artist }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val selectedAlbum = _selectionState.map { it.album }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val selectedPlaylist = _selectionState.map { it.playlist }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val selectedGenre = _selectionState.map { it.genre }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val selectedDecade = _selectionState.map { it.decade }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _sortOrder = MutableStateFlow(SortOrder.TITLE)
    val sortOrder: StateFlow<SortOrder> = _sortOrder.asStateFlow()

    fun setSortOrder(order: SortOrder) {
        _sortOrder.value = order
    }

    private fun fuzzyMatch(text: String, query: String): Boolean {
        if (text.contains(query, ignoreCase = true)) return true
        
        val cleanText = text.lowercase().trim()
        val cleanQuery = query.lowercase().trim()
        
        if (cleanQuery.length < 3) return false
        
        val textWords = cleanText.split(" ", "-", "_")
        val queryWords = cleanQuery.split(" ", "-", "_")
        
        for (qw in queryWords) {
            if (qw.isEmpty()) continue
            val match = textWords.any { tw ->
                tw.startsWith(qw) || tw.endsWith(qw) || levenshteinDistance(tw, qw) <= 1
            }
            if (match) return true
        }
        return false
    }

    private fun levenshteinDistance(s1: String, s2: String): Int {
        val dp = IntArray(s2.length + 1) { it }
        for (i in 1..s1.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..s2.length) {
                val temp = dp[j]
                if (s1[i - 1] == s2[j - 1]) {
                    dp[j] = prev
                } else {
                    dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + 1)
                }
                prev = temp
            }
        }
        return dp[s2.length]
    }

    val filteredSongs: StateFlow<List<Song>> = combine(_songs, _searchQuery, _selectionState, _sortOrder) { songs, query, selection, order ->
        val isPodcast = { song: Song -> song.duration > 1200000 && !song.manualNotPodcast }
        
        val baseList = when (selection.view) {
            View.PODCASTS -> songs.filter { isPodcast(it) }
            View.FAVORITES -> songs.filter { it.isFavorite && !it.isVideo }
            View.RECENTLY_PLAYED -> songs.filter { !isPodcast(it) && !it.isVideo && it.lastPlayed > 0 }.sortedByDescending { it.lastPlayed }
            View.MOST_PLAYED -> songs.filter { !isPodcast(it) && !it.isVideo && it.playCount > 0 }.sortedByDescending { it.playCount }
            View.RECENTLY_ADDED -> songs.filter { !isPodcast(it) && !it.isVideo }.sortedByDescending { it.dateAdded }
            View.NEVER_PLAYED -> songs.filter { !isPodcast(it) && !it.isVideo && it.playCount == 0 }.sortedByDescending { it.dateAdded }
            View.FORGOTTEN_FAVORITES -> songs.filter { it.isFavorite && !it.isVideo && (System.currentTimeMillis() - it.lastPlayed > 30L * 24 * 60 * 60 * 1000) }.sortedBy { it.lastPlayed }
            View.ARTIST_DETAIL -> songs.filter { !isPodcast(it) && !it.isVideo && MetadataCleaner.normalizeForComparison(it.artist) == MetadataCleaner.normalizeForComparison(selection.artist ?: "") }
            View.ALBUM_DETAIL -> songs.filter { 
                !isPodcast(it) && !it.isVideo &&
                MetadataCleaner.normalizeForComparison(it.album) == MetadataCleaner.normalizeForComparison(selection.album ?: "") &&
                (selection.artist == null || MetadataCleaner.normalizeForComparison(it.artist) == MetadataCleaner.normalizeForComparison(selection.artist ?: ""))
            }
            View.GENRE_DETAIL -> songs.filter { !isPodcast(it) && !it.isVideo && (it.genre ?: "Unknown").equals(selection.genre, ignoreCase = true) }
            View.DECADE_DETAIL -> songs.filter { 
                !isPodcast(it) && !it.isVideo && selection.decade != null && 
                (if (selection.decade > 0) (it.year >= selection.decade && it.year < selection.decade + 10) else it.year <= 0)
            }
            View.PLAYLIST_DETAIL -> {
                if (selection.playlist?.id ?: -1 < 0) {
                    when (selection.playlist?.name) {
                        "On Repeat" -> {
                            val twoWeeksAgo = System.currentTimeMillis() - (14L * 24 * 60 * 60 * 1000)
                            songs.filter { it.lastPlayed > twoWeeksAgo && !it.isVideo }.sortedByDescending { it.playCount }.take(50)
                        }
                        "The Time Machine" -> {
                            val sixMonthsAgo = System.currentTimeMillis() - (180L * 24 * 60 * 60 * 1000)
                            songs.filter { it.lastPlayed < sixMonthsAgo && it.isFavorite && !it.isVideo }.shuffled().take(50)
                        }
                        "New Discoveries" -> {
                            val sevenDaysAgo = System.currentTimeMillis() - (7L * 24 * 60 * 60 * 1000)
                            songs.filter { it.dateAdded > sevenDaysAgo && it.playCount == 0 && !it.isVideo }.sortedByDescending { it.dateAdded }
                        }
                        "Vibe: Energetic" -> {
                            val energeticGenres = listOf("rock", "metal", "edm", "dance", "electronic", "pop", "hip hop", "rap", "punk", "techno", "hardstyle", "gym", "workout", "power", "aggressive", "upbeat", "fast")
                            val matched = songs.filter { !isPodcast(it) && !it.isVideo && energeticGenres.any { g -> it.genre?.lowercase()?.contains(g) == true } }
                            if (matched.isEmpty()) {
                                songs.filter { !isPodcast(it) && !it.isVideo && (it.title.lowercase().contains("workout") || it.path.lowercase().contains("energetic")) }.take(100)
                            } else matched.shuffled().take(100)
                        }
                        "Vibe: Chill" -> {
                            val chillGenres = listOf("jazz", "acoustic", "lofi", "lo-fi", "ambient", "blues", "classical", "soul", "r&b", "chill", "relax", "folk", "downtempo", "smooth", "piano", "study", "sleep", "lounge", "easy listening", "new age", "instrumental", "meditation")
                            val matched = songs.filter { !isPodcast(it) && !it.isVideo && chillGenres.any { g -> it.genre?.lowercase()?.contains(g) == true } }
                            if (matched.isEmpty()) {
                                songs.filter { !isPodcast(it) && !it.isVideo && (it.title.lowercase().contains("chill") || it.path.lowercase().contains("chill")) }.take(100)
                            } else matched.shuffled().take(100)
                        }
                        "Vibe: Party" -> {
                            val partyGenres = listOf("dance", "pop", "edm", "disco", "funk", "party", "club", "house", "reggaeton", "remix", "festival")
                            val matched = songs.filter { !isPodcast(it) && !it.isVideo && partyGenres.any { g -> it.genre?.lowercase()?.contains(g) == true } }
                            if (matched.isEmpty()) {
                                songs.filter { !isPodcast(it) && !it.isVideo && (it.title.lowercase().contains("party") || it.path.lowercase().contains("party")) }.take(100)
                            } else matched.shuffled().take(100)
                        }
                        else -> {
                            val playlistId = selection.playlist?.id ?: -1
                            if (playlistId <= -1000) {
                                val realId = -playlistId - 1000
                                val smartPlaylist = repository.metadataDao.getAllSmartPlaylists().find { it.id == realId }
                                if (smartPlaylist != null) {
                                    getSongsForSmartPlaylist(smartPlaylist, songs.filter { !it.isVideo })
                                } else emptyList()
                            } else emptyList()
                        }
                    }
                } else {
                    songs.filter { it.path in selection.playlistPaths }
                }
            }
            else -> songs.filter { !isPodcast(it) && !it.isVideo }
        }

        val sortedList = when (order) {
            SortOrder.TITLE -> baseList.sortedBy { it.title.lowercase() }
            SortOrder.ARTIST -> baseList.sortedBy { it.artist.lowercase() }
            SortOrder.ALBUM -> baseList.sortedBy { it.album.lowercase() }
            SortOrder.GENRE -> baseList.sortedBy { it.genre?.lowercase() ?: "zzz" }
            SortOrder.DATE_ADDED -> baseList.sortedByDescending { it.dateAdded }
            SortOrder.PLAY_COUNT -> baseList.sortedByDescending { it.playCount }
        }

        if (query.isBlank()) {
            sortedList
        } else {
            sortedList.filter { song ->
                fuzzyMatch(song.title, query) ||
                fuzzyMatch(song.artist, query) ||
                fuzzyMatch(song.album, query)
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _currentSong = mutableStateOf<Song?>(null)
    val currentSong: State<Song?> = _currentSong

    private val _editingSong = mutableStateOf<Song?>(null)
    val editingSong: State<Song?> = _editingSong

    fun setEditingSong(song: Song?) {
        _editingSong.value = song
        if (song != null) setView(View.TAG_EDITOR)
    }

    fun startTrimmer(song: Song) {
        _editingSong.value = song
        setView(View.TRIMMER)
    }

    private val _isTrimming = MutableStateFlow(false)
    val isTrimming = _isTrimming.asStateFlow()

    fun trimAudio(song: Song, startTimeMs: Long, endTimeMs: Long) {
        if (startTimeMs >= endTimeMs) return
        
        viewModelScope.launch(Dispatchers.IO) {
            _isTrimming.value = true
            try {
                val inputPath = song.path
                val extension = inputPath.substringAfterLast(".", "mp3")
                val outputFile = File(
                    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC),
                    "Trimmed_${System.currentTimeMillis()}.$extension"
                )
                
                val extractor = android.media.MediaExtractor()
                extractor.setDataSource(inputPath)
                
                val trackIndex = 0 
                extractor.selectTrack(trackIndex)
                val format = extractor.getTrackFormat(trackIndex)
                
                val muxer = android.media.MediaMuxer(outputFile.absolutePath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val muxerTrackIndex = muxer.addTrack(format)
                muxer.start()
                
                val bufferSize = 1024 * 1024
                val buffer = java.nio.ByteBuffer.allocate(bufferSize)
                val bufferInfo = android.media.MediaCodec.BufferInfo()
                
                extractor.seekTo(startTimeMs * 1000, android.media.MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                
                while (true) {
                    bufferInfo.offset = 0
                    bufferInfo.size = extractor.readSampleData(buffer, 0)
                    if (bufferInfo.size < 0) break
                    
                    bufferInfo.presentationTimeUs = extractor.sampleTime
                    if (bufferInfo.presentationTimeUs > endTimeMs * 1000) break
                    
                    bufferInfo.flags = extractor.sampleFlags
                    muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
                    extractor.advance()
                }
                
                muxer.stop()
                muxer.release()
                extractor.release()
                
                repository.metadataDao.insertMetadata(com.steel101.musicplayer.data.MetadataEntity(
                    songKey = outputFile.absolutePath,
                    artistMbid = null, albumMbid = null, artistImageUrl = null, albumImageUrl = null,
                    enrichedTitle = outputFile.nameWithoutExtension,
                    enrichedArtist = song.artist,
                    enrichedAlbum = "Trimmed",
                    isHidden = true,
                    hasEmbeddedArt = false,
                    hasEmbeddedArtChecked = true
                ))
                
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Saved to: ${outputFile.name} (Hidden from library)", android.widget.Toast.LENGTH_LONG).show()
                    loadSongs()
                    setView(View.SONGS)
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Trim failed", e)
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Trim failed: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
                }
            } finally {
                _isTrimming.value = false
            }
        }
    }

    private val _backImageUrl = mutableStateOf<String?>(null)
    val backImageUrl: State<String?> = _backImageUrl

    private val _currentMediaItemIndex = mutableIntStateOf(0)
    val currentMediaItemIndex: State<Int> = _currentMediaItemIndex

    private val _isPlaying = mutableStateOf(false)
    val isPlaying: State<Boolean> = _isPlaying

    private val _playbackPosition = mutableLongStateOf(0L)
    val playbackPosition: State<Long> = _playbackPosition

    private val _currentLyrics = mutableStateOf<List<LyricLine>>(emptyList())
    val currentLyrics: State<List<LyricLine>> = _currentLyrics

    private val _showLyrics = mutableStateOf(false)
    val showLyrics: State<Boolean> = _showLyrics

    private val _repeatMode = mutableIntStateOf(Player.REPEAT_MODE_OFF)
    val repeatMode: State<Int> = _repeatMode

    private val _shuffleMode = mutableStateOf(false)
    val shuffleMode: State<Boolean> = _shuffleMode

    private val _playlists = MutableStateFlow<List<PlaylistEntity>>(emptyList())
    val playlists = _playlists.asStateFlow()

    private val _smartPlaylists = MutableStateFlow<List<SmartPlaylistEntity>>(emptyList())
    val smartPlaylists = _smartPlaylists.asStateFlow()

    fun loadSmartPlaylists() {
        viewModelScope.launch {
            _smartPlaylists.value = repository.metadataDao.getAllSmartPlaylists()
        }
    }

    fun createSmartPlaylist(name: String, rulesJson: String) {
        viewModelScope.launch {
            repository.metadataDao.insertSmartPlaylist(SmartPlaylistEntity(name = name, rulesJson = rulesJson))
            loadPlaylists()
            loadSmartPlaylists()
        }
    }

    fun getSongsForSmartPlaylist(playlist: SmartPlaylistEntity, songsToFilter: List<Song>? = null): List<Song> {
        val allSongs = songsToFilter ?: _songs.value
        
        try {
            val rules = com.google.gson.Gson().fromJson(playlist.rulesJson, Map::class.java) as Map<String, Any>
            var filtered = allSongs
            
            rules["genre"]?.let { g ->
                filtered = filtered.filter { it.genre?.equals(g as String, ignoreCase = true) == true }
            }
            rules["minYear"]?.let { y ->
                filtered = filtered.filter { it.year >= (y as Double).toInt() }
            }
            rules["maxYear"]?.let { y ->
                filtered = filtered.filter { it.year <= (y as Double).toInt() }
            }
            rules["minPlayCount"]?.let { p ->
                filtered = filtered.filter { it.playCount >= (p as Double).toInt() }
            }
            rules["isFavorite"]?.let { f ->
                if (f as Boolean) filtered = filtered.filter { it.isFavorite }
            }
            
            val limit = (rules["limit"] as? Double)?.toInt() ?: 100
            return filtered.shuffled().take(limit)
        } catch (e: Exception) {
            return when (playlist.name) {
                "Recently Added" -> allSongs.sortedByDescending { it.dateAdded }.take(50)
                "Most Played" -> allSongs.sortedByDescending { it.playCount }.filter { it.playCount > 0 }
                "Favorites" -> allSongs.filter { it.isFavorite }
                "Never Played" -> allSongs.filter { it.playCount == 0 }
                else -> allSongs
            }
        }
    }

    private val _dominantColor = mutableIntStateOf(0xFF1C1B1F.toInt())
    val dominantColor: State<Int> = _dominantColor

    private val _sleepTimerMillis = mutableLongStateOf(0L)
    val sleepTimerMillis: State<Long> = _sleepTimerMillis

    private val _sleepTimerFinishSong = MutableStateFlow(sharedPrefs.getBoolean("sleep_timer_finish_song", false))
    val sleepTimerFinishSong: StateFlow<Boolean> = _sleepTimerFinishSong.asStateFlow()

    private val _crossfadeDuration = MutableStateFlow(sharedPrefs.getInt("crossfade_duration", 2))
    val crossfadeDuration: StateFlow<Int> = _crossfadeDuration.asStateFlow()

    private val _limiterEnabled = MutableStateFlow(sharedPrefs.getBoolean("limiter_enabled", false))
    val limiterEnabled: StateFlow<Boolean> = _limiterEnabled.asStateFlow()

    private val _skipSilenceEnabled = MutableStateFlow(sharedPrefs.getBoolean("skip_silence_enabled", false))
    val skipSilenceEnabled: StateFlow<Boolean> = _skipSilenceEnabled.asStateFlow()

    private val _reverbPreset = MutableStateFlow(sharedPrefs.getInt("reverb_preset", 0))
    val reverbPreset: StateFlow<Int> = _reverbPreset.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(sharedPrefs.getFloat("playback_speed", 1.0f))
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    private val _playbackPitch = MutableStateFlow(sharedPrefs.getFloat("playback_pitch", 1.0f))
    val playbackPitch: StateFlow<Float> = _playbackPitch.asStateFlow()

    private val _gridColumns = MutableStateFlow(sharedPrefs.getInt("grid_columns", 2))
    val gridColumns: StateFlow<Int> = _gridColumns.asStateFlow()

    fun setGridColumns(columns: Int) {
        _gridColumns.value = columns
        sharedPrefs.edit().putInt("grid_columns", columns).apply()
    }

    private val _glassEffectEnabled = MutableStateFlow(sharedPrefs.getBoolean("glass_effect_enabled", true))
    val glassEffectEnabled: StateFlow<Boolean> = _glassEffectEnabled.asStateFlow()

    fun setGlassEffectEnabled(enabled: Boolean) {
        _glassEffectEnabled.value = enabled
        sharedPrefs.edit().putBoolean("glass_effect_enabled", enabled).apply()
    }

    private val _dynamicThemingEnabled = MutableStateFlow(sharedPrefs.getBoolean("dynamic_theming_enabled", true))
    val dynamicThemingEnabled: StateFlow<Boolean> = _dynamicThemingEnabled.asStateFlow()

    fun setDynamicThemingEnabled(enabled: Boolean) {
        _dynamicThemingEnabled.value = enabled
        sharedPrefs.edit().putBoolean("dynamic_theming_enabled", enabled).apply()
    }

    fun exportLibraryData(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val metadata = repository.metadataDao.getAllMetadata()
                val playlists = repository.metadataDao.getAllPlaylists()
                val smartPlaylists = repository.metadataDao.getAllSmartPlaylists()
                
                val data = mapOf(
                    "metadata" to metadata,
                    "playlists" to playlists,
                    "smart_playlists" to smartPlaylists
                )
                
                val json = com.google.gson.Gson().toJson(data)
                context.contentResolver.openOutputStream(uri)?.use { 
                    it.write(json.toByteArray())
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Export failed", e)
            }
        }
    }

    fun importLibraryData(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val json = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                if (json != null) {
                    val data = com.google.gson.Gson().fromJson(json, Map::class.java)
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Import failed", e)
            }
        }
    }

    private val _excludedFolders = MutableStateFlow<List<String>>(emptyList())
    val excludedFolders: StateFlow<List<String>> = _excludedFolders.asStateFlow()

    fun addExcludedFolder(path: String) {
        viewModelScope.launch {
            repository.addExcludedFolder(path)
            loadExcludedFolders()
            loadSongs()
        }
    }

    fun removeExcludedFolder(path: String) {
        viewModelScope.launch {
            repository.removeExcludedFolder(path)
            loadExcludedFolders()
            loadSongs()
        }
    }

    private fun loadExcludedFolders() {
        viewModelScope.launch {
            _excludedFolders.value = repository.getExcludedFolders()
        }
    }

    private val _audioSessionId = mutableIntStateOf(0)
    val audioSessionId: State<Int> = _audioSessionId

    private val _visualizerData = mutableStateOf(FloatArray(32))
    val visualizerData: State<FloatArray> = _visualizerData

    private var visualizer: android.media.audiofx.Visualizer? = null

    fun setLimiterEnabled(enabled: Boolean) {
        _limiterEnabled.value = enabled
        sharedPrefs.edit().putBoolean("limiter_enabled", enabled).apply()
        sendEqCommand("SET_LIMITER_ENABLED", Bundle().apply { putBoolean("enabled", enabled) })
    }

    fun setSkipSilenceEnabled(enabled: Boolean) {
        _skipSilenceEnabled.value = enabled
        sharedPrefs.edit().putBoolean("skip_silence_enabled", enabled).apply()
        sendEqCommand("SET_SKIP_SILENCE_ENABLED", Bundle().apply { putBoolean("enabled", enabled) })
    }

    fun setReverbPreset(preset: Int) {
        _reverbPreset.value = preset
        sharedPrefs.edit().putInt("reverb_preset", preset).apply()
        sendEqCommand("SET_REVERB_PRESET", Bundle().apply { putInt("preset", preset) })
    }

    fun setPlaybackSpeed(speed: Float) {
        _playbackSpeed.value = speed
        sharedPrefs.edit().putFloat("playback_speed", speed).apply()
        sendEqCommand("SET_PLAYBACK_SPEED", Bundle().apply { putFloat("speed", speed) })
    }

    fun setPlaybackPitch(pitch: Float) {
        _playbackPitch.value = pitch
        sharedPrefs.edit().putFloat("playback_pitch", pitch).apply()
        sendEqCommand("SET_PLAYBACK_PITCH", Bundle().apply { putFloat("pitch", pitch) })
    }

    private val _bitPerfectEnabled = MutableStateFlow(sharedPrefs.getBoolean("bit_perfect_enabled", false))
    val bitPerfectEnabled = _bitPerfectEnabled.asStateFlow()

    fun setBitPerfectEnabled(enabled: Boolean) {
        _bitPerfectEnabled.value = enabled
        sharedPrefs.edit().putBoolean("bit_perfect_enabled", enabled).apply()
        sendEqCommand("SET_BIT_PERFECT_ENABLED", Bundle().apply { putBoolean("enabled", enabled) })
    }

    private val _ignoreNoMedia = MutableStateFlow(sharedPrefs.getBoolean("ignore_nomedia", false))
    val ignoreNoMedia = _ignoreNoMedia.asStateFlow()

    fun setIgnoreNoMedia(enabled: Boolean) {
        _ignoreNoMedia.value = enabled
        sharedPrefs.edit().putBoolean("ignore_nomedia", enabled).apply()
        loadSongs()
    }

    private fun setupVisualizer(sessionId: Int) {
        if (sessionId <= 0) return
        try {
            visualizer?.release()
            visualizer = android.media.audiofx.Visualizer(sessionId).apply {
                captureSize = android.media.audiofx.Visualizer.getCaptureSizeRange()[1]
                setDataCaptureListener(object : android.media.audiofx.Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: android.media.audiofx.Visualizer?, waveform: ByteArray?, samplingRate: Int) {}
                    override fun onFftDataCapture(v: android.media.audiofx.Visualizer?, fft: ByteArray?, samplingRate: Int) {
                        if (fft != null) {
                            val magnitudes = FloatArray(32)
                            for (i in 0 until 32) {
                                val startBin = i * 2 + 2
                                val endBin = startBin + 2
                                
                                var maxMag = 0f
                                for (j in startBin until endBin) {
                                    if (j * 2 + 1 < fft.size) {
                                        val real = fft[j * 2].toInt()
                                        val imag = fft[j * 2 + 1].toInt()
                                        val mag = Math.sqrt((real * real + imag * imag).toDouble()).toFloat()
                                        if (mag > maxMag) maxMag = mag
                                    }
                                }
                                val divisor = if (i < 4) 40f else if (i < 8) 25f else 16f
                                magnitudes[i] = maxMag / divisor
                            }
                            viewModelScope.launch(Dispatchers.Main) {
                                _visualizerData.value = magnitudes
                            }
                        }
                    }
                }, android.media.audiofx.Visualizer.getMaxCaptureRate() / 2, false, true)
                enabled = true
            }
        } catch (e: Exception) {
            android.util.Log.e("MusicViewModel", "Failed to setup visualizer", e)
        }
    }

    fun setSleepTimerFinishSong(enabled: Boolean) {
        _sleepTimerFinishSong.value = enabled
        sharedPrefs.edit().putBoolean("sleep_timer_finish_song", enabled).apply()
    }

    fun setCrossfadeDuration(seconds: Int) {
        _crossfadeDuration.value = seconds
        sharedPrefs.edit().putInt("crossfade_duration", seconds).apply()
        sendEqCommand("SET_CROSSFADE", Bundle().apply { putInt("duration", seconds) })
    }

    private val _eqEnabled = MutableStateFlow(sharedPrefs.getBoolean("eq_enabled", false))
    val eqEnabled: StateFlow<Boolean> = _eqEnabled.asStateFlow()

    private val _bassBoostStrength = MutableStateFlow(sharedPrefs.getInt("bass_boost", 0))
    val bassBoostStrength: StateFlow<Int> = _bassBoostStrength.asStateFlow()

    private val _virtualizerStrength = MutableStateFlow(sharedPrefs.getInt("virtualizer", 0))
    val virtualizerStrength: StateFlow<Int> = _virtualizerStrength.asStateFlow()

    private val _eqBands = MutableStateFlow(
        (0..9).associateWith { sharedPrefs.getInt("eq_band_$it", 0) }
    )
    val eqBands: StateFlow<Map<Int, Int>> = _eqBands.asStateFlow()

    fun setEqEnabled(enabled: Boolean) {
        _eqEnabled.value = enabled
        sharedPrefs.edit().putBoolean("eq_enabled", enabled).apply()
        sendEqCommand("SET_EQ_ENABLED", Bundle().apply { putBoolean("enabled", enabled) })
    }

    fun setEqBand(band: Int, level: Int) {
        val current = _eqBands.value.toMutableMap()
        current[band] = level
        _eqBands.value = current
        sharedPrefs.edit().putInt("eq_band_$band", level).apply()
        sendEqCommand("SET_EQ_BAND", Bundle().apply {
            putInt("band", band)
            putInt("level", level)
        })
    }

    fun applyEqPreset(preset: Map<Int, Int>) {
        val current = _eqBands.value.toMutableMap()
        preset.forEach { (band, level) ->
            current[band] = level
            sharedPrefs.edit().putInt("eq_band_$band", level).apply()
            sendEqCommand("SET_EQ_BAND", Bundle().apply {
                putInt("band", band)
                putInt("level", level)
            })
        }
        _eqBands.value = current
    }

    fun setBassBoost(strength: Int) {
        _bassBoostStrength.value = strength
        sharedPrefs.edit().putInt("bass_boost", strength).apply()
        sendEqCommand("SET_BASS_BOOST", Bundle().apply { putInt("strength", strength) })
    }

    fun setVirtualizer(strength: Int) {
        _virtualizerStrength.value = strength
        sharedPrefs.edit().putInt("virtualizer", strength).apply()
        sendEqCommand("SET_VIRTUALIZER", Bundle().apply { putInt("strength", strength) })
    }

    private fun sendEqCommand(action: String, args: Bundle) {
        controller?.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
    }

    enum class SortOrder { TITLE, ARTIST, ALBUM, GENRE, DATE_ADDED, PLAY_COUNT }
    enum class View { SONGS, ARTISTS, ALBUMS, ARTIST_DETAIL, ALBUM_DETAIL, FAVORITES, PLAYLISTS, PLAYLIST_DETAIL, RECENTLY_PLAYED, MOST_PLAYED, RECENTLY_ADDED, NEVER_PLAYED, EQUALIZER, SETTINGS, QUEUE, PODCASTS, GENRES, GENRE_DETAIL, FOLDERS, INSIGHTS, FORGOTTEN_FAVORITES, YT_SEARCH, DECADES, DECADE_DETAIL, ABOUT, DISCOVER, TAG_EDITOR, MUSIC_QUIZ, TRIMMER, SMART_PLAYLIST_BUILDER }
    data class LyricLine(val timeMs: Long, val text: String, var translatedText: String? = null)

    private val _artistBio = MutableStateFlow<String?>(null)
    val artistBio: StateFlow<String?> = _artistBio.asStateFlow()

    private val _artistDiscography = MutableStateFlow<List<com.steel101.musicplayer.network.AudioDbAlbum>>(emptyList())
    val artistDiscography: StateFlow<List<com.steel101.musicplayer.network.AudioDbAlbum>> = _artistDiscography.asStateFlow()

    private val _mbAlbumTracks = MutableStateFlow<List<com.steel101.musicplayer.network.MBTrack>>(emptyList())
    val mbAlbumTracks: StateFlow<List<com.steel101.musicplayer.network.MBTrack>> = _mbAlbumTracks.asStateFlow()

    private val _isFetchingMbTracks = mutableStateOf(false)
    val isFetchingMbTracks: State<Boolean> = _isFetchingMbTracks

    fun fetchAlbumTracksFromMusicBrainz(albumTitle: String, artistName: String) {
        if (!_isOnlineMode.value) return
        viewModelScope.launch {
            _isFetchingMbTracks.value = true
            _mbAlbumTracks.value = emptyList()
            try {
                val primaryArtist = artistName
                    .split(Regex("(?i)\\s+(feat\\.?|ft\\.?|featuring|with|&|,|/)\\s+"))
                    .firstOrNull()?.trim() ?: artistName.trim()

                var tracksList = emptyList<com.steel101.musicplayer.network.MBTrack>()

                // 1. Try MusicBrainz first for official complete album track list
                try {
                    var query = "release:\"$albumTitle\" AND artist:\"$primaryArtist\""
                    var searchResponse = musicBrainzService.searchRelease(query)
                    var release = searchResponse.releases?.firstOrNull()

                    if (release == null) {
                        query = "release:\"$albumTitle\""
                        searchResponse = musicBrainzService.searchRelease(query)
                        release = searchResponse.releases?.firstOrNull()
                    }

                    if (release != null) {
                        val details = musicBrainzService.getRelease(release.id)
                        val mbTracks = details.media?.flatMap { it.tracks ?: emptyList() } ?: emptyList()
                        if (mbTracks.isNotEmpty()) {
                            tracksList = mbTracks.sortedBy { it.position }
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("MusicViewModel", "Failed MB album tracks search", e)
                }

                // 2. Try iTunes lookup / search
                var itunesTracks = emptyList<com.steel101.musicplayer.network.MBTrack>()
                try {
                    val albumSearch = itunesService.search(term = "$primaryArtist $albumTitle", entity = "album", limit = 10)
                    val collection = albumSearch.results?.firstOrNull {
                        val cName = it.collectionName ?: ""
                        cName.contains(albumTitle, ignoreCase = true) || albumTitle.contains(cName, ignoreCase = true)
                    } ?: albumSearch.results?.firstOrNull()

                    val items = if (collection?.collectionId != null) {
                        itunesService.lookup(id = collection.collectionId.toString(), entity = "song", limit = 200).results ?: emptyList()
                    } else {
                        itunesService.search(term = "$primaryArtist $albumTitle", entity = "song", limit = 100).results ?: emptyList()
                    }

                    itunesTracks = items
                        .filter { !it.trackName.isNullOrBlank() }
                        .filter { item ->
                            val cName = item.collectionName ?: ""
                            val aName = item.artistName ?: ""
                            cName.contains(albumTitle, ignoreCase = true) || albumTitle.contains(cName, ignoreCase = true) ||
                                    aName.contains(primaryArtist, ignoreCase = true) || primaryArtist.contains(aName, ignoreCase = true)
                        }
                        .distinctBy { it.trackName?.lowercase()?.trim() }
                        .sortedBy { it.trackNumber ?: 999 }
                        .mapIndexed { index, item ->
                            com.steel101.musicplayer.network.MBTrack(
                                id = item.trackName ?: index.toString(),
                                position = item.trackNumber ?: (index + 1),
                                title = item.trackName ?: "Unknown Track",
                                recording = null
                            )
                        }
                } catch (e: Exception) {
                    android.util.Log.e("MusicViewModel", "Failed iTunes album tracks search", e)
                }

                // Pick whichever source returned MORE tracks
                if (itunesTracks.size > tracksList.size) {
                    tracksList = itunesTracks
                }

                // 3. Fallback to local library tracks for this album
                if (tracksList.isEmpty()) {
                    val localTracks = _songs.value.filter {
                        it.album.equals(albumTitle, ignoreCase = true) &&
                                (it.artist.contains(primaryArtist, ignoreCase = true) || primaryArtist.contains(it.artist, ignoreCase = true))
                    }.sortedBy { it.trackNumber }.mapIndexed { index, song ->
                        com.steel101.musicplayer.network.MBTrack(
                            id = song.id.toString(),
                            position = if (song.trackNumber > 0) song.trackNumber else (index + 1),
                            title = song.title,
                            recording = null
                        )
                    }
                    tracksList = localTracks
                }

                _mbAlbumTracks.value = tracksList

            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Failed to fetch album tracks", e)
            } finally {
                _isFetchingMbTracks.value = false
            }
        }
    }

    private val _isFetchingArtistInfo = mutableStateOf(false)
    val isFetchingArtistInfo: State<Boolean> = _isFetchingArtistInfo

    private val _ytSearchResults = MutableStateFlow<List<StreamInfoItem>>(emptyList())
    val ytSearchResults: StateFlow<List<StreamInfoItem>> = _ytSearchResults.asStateFlow()

    private val fingerprintSemaphore = Semaphore(1)

    private val _discoveryResults = MutableStateFlow<Map<String, List<StreamInfoItem>>>(emptyMap())
    val discoveryResults: StateFlow<Map<String, List<StreamInfoItem>>> = _discoveryResults.asStateFlow()

    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()

    fun discoverMusic() {
        if (!_isOnlineMode.value || _isDiscovering.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _isDiscovering.value = true
            try {
                val results = mutableMapOf<String, List<StreamInfoItem>>()
                val youtube = ServiceList.YouTube
                val itemsPerRow = 15

                fun getMusicResults(query: String): List<StreamInfoItem> {
                    fun fetchWithFilter(filter: String): List<StreamInfoItem> {
                        return try {
                            val qh = youtube.searchQHFactory.fromQuery(query, listOf(filter), "")
                            val extractor = youtube.getSearchExtractor(qh)
                            extractor.fetchPage()
                            extractor.initialPage.items.filterIsInstance<StreamInfoItem>()
                                .filter { it.streamType == StreamType.AUDIO_STREAM || it.streamType == StreamType.VIDEO_STREAM }
                        } catch (e: Exception) { emptyList() }
                    }

                    var items = fetchWithFilter("songs")
                    if (items.isEmpty()) {
                        items = fetchWithFilter("music_songs")
                    }
                    if (items.isEmpty()) {
                        try {
                            val extractor = youtube.getSearchExtractor(query)
                            extractor.fetchPage()
                            items = extractor.initialPage.items.filterIsInstance<StreamInfoItem>()
                        } catch (e: Exception) {}
                    }
                    return items
                }

                val topArtists = _songs.value
                    .filter { it.playCount > 0 }
                    .groupBy { it.artist }
                    .toList()
                    .sortedByDescending { it.second.sumOf { s -> s.playCount } }
                    .take(3)
                    .map { it.first }

                topArtists.forEach { artist ->
                    val musicItems = getMusicResults("$artist similar artists mix")
                    if (musicItems.isNotEmpty()) {
                        results["More like $artist"] = musicItems.take(itemsPerRow)
                    }
                }

                val trendingQueries = listOf(
                    "Global Top 100 Songs 2024" to "Global Hits",
                    "Viral TikTok Songs 2024" to "Viral Now",
                    "New Music Friday Playlist 2024" to "Fresh Releases",
                    "Billboard Hot 100 Today" to "Chart Toppers"
                ).shuffled().take(3)

                trendingQueries.forEach { (query, title) ->
                    val musicItems = getMusicResults(query)
                    if (musicItems.isNotEmpty()) {
                        results[title] = musicItems.take(itemsPerRow)
                    }
                }

                val moodQueries = listOf(
                    "Chill Lofi Hip Hop Mix" to "Relax & Chill",
                    "High Energy Workout Music 2024" to "Workout Pump",
                    "Deep Focus Study Music" to "Focus & Study",
                    "Late Night Driving Vibes" to "Night Drive",
                    "Coffee Shop Acoustic Vibes" to "Acoustic Morning",
                    "Party Hits Mix 2024" to "Party Time",
                    "Sad Soulful Melodies" to "Heartbreak & Soul",
                    "Epic Cinematic Orchestral Music" to "Cinematic Power"
                ).shuffled().take(4)

                moodQueries.forEach { (query, title) ->
                    val musicItems = getMusicResults(query)
                    if (musicItems.isNotEmpty()) {
                        results[title] = musicItems.take(itemsPerRow)
                    }
                }

                val eraQueries = listOf(
                    "80s Rock & Pop Hits" to "80s Classics",
                    "90s RnB & Hip Hop Essentials" to "90s Nostalgia",
                    "2000s Pop Punk & Emo Hits" to "00s Rewind",
                    "70s Disco & Funk Essentials" to "Disco Fever",
                    "60s Rock and Roll Legends" to "The Golden 60s"
                ).shuffled().take(3)

                eraQueries.forEach { (query, title) ->
                    val musicItems = getMusicResults(query)
                    if (musicItems.isNotEmpty()) {
                        results[title] = musicItems.take(itemsPerRow)
                    }
                }

                val genreExploration = listOf(
                    "Best Modern Jazz 2024" to "Explore Jazz",
                    "Top Techno & House Mixes 2024" to "Dance Floor",
                    "Rising Indie Pop Artists" to "Indie Discoveries",
                    "Latin Hits 2024 Reggaeton" to "Latin Vibes",
                    "Modern Country Essentials 2024" to "Modern Country",
                    "Deep Blues & Rock Legends" to "Blues & Soul",
                    "Best K-Pop Hits 2024" to "K-Pop Wave",
                    "Reggae & Dancehall Classics" to "Island Vibes"
                ).shuffled().take(4)

                genreExploration.forEach { (query, title) ->
                    val musicItems = getMusicResults(query)
                    if (musicItems.isNotEmpty()) {
                        results[title] = musicItems.take(itemsPerRow)
                    }
                }

                val instrumentalQueries = listOf(
                    "Rainy Night Jazz Piano" to "Rainy Jazz",
                    "Nature Sounds & Ambient Meditation" to "Zen Mode",
                    "Acoustic Guitar Fingerstyle Covers" to "Guitar Legends",
                    "Synthesizer Dark Synthwave Mix" to "Retro Future"
                ).shuffled().take(2)

                instrumentalQueries.forEach { (query, title) ->
                    val musicItems = getMusicResults(query)
                    if (musicItems.isNotEmpty()) {
                        results[title] = musicItems.take(itemsPerRow)
                    }
                }

                val hiddenGemsItems = getMusicResults("underrated artists hidden gems 2024")
                if (hiddenGemsItems.isNotEmpty()) {
                    results["Hidden Gems"] = hiddenGemsItems.take(itemsPerRow)
                }

                _discoveryResults.value = results
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Discovery failed", e)
            } finally {
                _isDiscovering.value = false
            }
        }
    }

    data class QuizState(
        val currentSong: Song? = null,
        val options: List<String> = emptyList(),
        val score: Int = 0,
        val attempts: Int = 0,
        val lastCorrect: Boolean? = null
    )
    private val _quizState = MutableStateFlow(QuizState())
    val quizState = _quizState.asStateFlow()

    fun startNewQuiz() {
        val allSongs = _songs.value.filter { !it.isHidden }
        if (allSongs.size < 4) return
        
        val correctSong = allSongs.random()
        val otherOptions = allSongs.filter { it.id != correctSong.id }.shuffled().take(3).map { it.title }
        val options = (otherOptions + correctSong.title).shuffled()
        
        _quizState.value = _quizState.value.copy(
            currentSong = correctSong,
            options = options,
            lastCorrect = null
        )
        
        playSong(correctSong)
        viewModelScope.launch {
            delay(1000)
            val randomStart = if (correctSong.duration > 10000) (0..(correctSong.duration - 10000)).random() else 0L
            seekTo(randomStart)
        }
    }

    fun resetQuiz() {
        _quizState.value = QuizState()
        startNewQuiz()
    }

    fun submitQuizAnswer(answer: String) {
        val isCorrect = answer == _quizState.value.currentSong?.title
        _quizState.value = _quizState.value.copy(
            score = if (isCorrect) _quizState.value.score + 1 else _quizState.value.score,
            attempts = _quizState.value.attempts + 1,
            lastCorrect = isCorrect
        )
        if (isCorrect) {
            viewModelScope.launch {
                delay(1500)
                startNewQuiz()
            }
        }
    }

    private val streamingServer = com.steel101.musicplayer.network.LocalStreamingServer()
    private val _isStreaming = MutableStateFlow(false)
    val isStreaming = _isStreaming.asStateFlow()

    fun toggleStreaming() {
        if (_isStreaming.value) {
            streamingServer.stop()
            _isStreaming.value = false
        } else {
            streamingServer.start(8080, { _currentSong.value }, { _songs.value })
            _isStreaming.value = true
        }
    }

    fun getStreamingUrl(): String? {
        return try {
            val ip = streamingServer.getIpAddress()
            if (ip != null) "http://$ip:8080" else null
        } catch (e: Exception) {
            null
        }
    }

    private val _isSearchingYt = mutableStateOf(false)
    val isSearchingYt: State<Boolean> = _isSearchingYt

    private val _ytSearchSourceMusic = MutableStateFlow(false)
    val ytSearchSourceMusic: StateFlow<Boolean> = _ytSearchSourceMusic.asStateFlow()

    fun setYtSearchSourceMusic(enabled: Boolean) {
        _ytSearchSourceMusic.value = enabled
    }

    fun searchYoutube(query: String) {
        if (query.isBlank() || !_isOnlineMode.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _isSearchingYt.value = true
            try {
                val service = ServiceList.YouTube
                var searchExtractor = if (_ytSearchSourceMusic.value) {
                    try {
                        val qh = service.getSearchQHFactory().fromQuery(query, listOf("songs"), "")
                        service.getSearchExtractor(qh)
                    } catch (e: Exception) {
                        try {
                            val qh = service.getSearchQHFactory().fromQuery(query, listOf("music_songs"), "")
                            service.getSearchExtractor(qh)
                        } catch (e2: Exception) {
                            service.getSearchExtractor(query)
                        }
                    }
                } else {
                    service.getSearchExtractor(query)
                }

                searchExtractor.fetchPage()
                
                if (_ytSearchSourceMusic.value && searchExtractor.initialPage.items.isEmpty()) {
                    try {
                        val qh = service.getSearchQHFactory().fromQuery(query, listOf("music_songs"), "")
                        val altExtractor = service.getSearchExtractor(qh)
                        altExtractor.fetchPage()
                        if (altExtractor.initialPage.items.isNotEmpty()) {
                            searchExtractor = altExtractor
                        }
                    } catch (e: Exception) {}
                }

                val results = searchExtractor.initialPage.items.filterIsInstance<StreamInfoItem>()
                    .filter { 
                        if (_ytSearchSourceMusic.value) {
                            it.streamType == StreamType.AUDIO_STREAM || it.streamType == StreamType.VIDEO_STREAM
                        } else true
                    }
                _ytSearchResults.value = results
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Failed to search YT", e)
                _ytSearchResults.value = emptyList()
            } finally {
                _isSearchingYt.value = false
            }
        }
    }

    val downloadingTracks: StateFlow<Map<String, Float>> = com.steel101.musicplayer.network.DownloadStatus.downloadingTracks

    init {
        viewModelScope.launch {
            com.steel101.musicplayer.network.DownloadStatus.onDownloadFinished.collect { trackKey ->
                if (trackKey != null) {
                    val safeTrackKey = trackKey.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    
                    repository.scanMusicFolder()
                    
                    delay(3000) 
                    loadSongs()
                    
                    val maxRetries = 5
                    var retries = 0
                    var song: Song? = null
                    
                    while (song == null && retries < maxRetries) {
                        song = _songs.value.find { s ->
                            val cleanPath = s.path.substringAfterLast("/")
                            cleanPath.contains(safeTrackKey, ignoreCase = true) ||
                            "${s.artist} - ${s.title}".contains(trackKey, ignoreCase = true)
                        }
                        if (song == null) {
                            delay(2000)
                            loadSongs()
                            retries++
                        }
                    }
                    
                    song?.let { s ->
                        android.util.Log.d("MusicViewModel", "Post-download: Found song ${s.title}, starting enrichment")
                        
                        val cacheFile = File(context.cacheDir, "artwork/$safeTrackKey.jpg")
                        val forcedArt = if (cacheFile.exists()) {
                            android.util.Log.d("MusicViewModel", "Found cached YT thumbnail: ${cacheFile.absolutePath}")
                            cacheFile.absolutePath
                        } else {
                            android.util.Log.w("MusicViewModel", "YT thumbnail NOT found in cache for $safeTrackKey")
                            null
                        }
                        
                        enrichMetadata(s, forcedAlbumArt = forcedArt)
                        
                        delay(1000)
                        loadSongs()
                    }
                }
            }
        }
    }

    fun downloadFromYoutube(trackTitle: String, artistName: String, isVideo: Boolean = false) {
        val intent = Intent(context, com.steel101.musicplayer.network.DownloadService::class.java).apply {
            putExtra("trackTitle", trackTitle)
            putExtra("artistName", artistName)
            putExtra("isVideo", isVideo)
        }
        context.startForegroundService(intent)
        val msg = if (isVideo) "Started video download" else "Started download"
        android.widget.Toast.makeText(context, "$msg: $trackTitle", android.widget.Toast.LENGTH_SHORT).show()
    }

    fun fetchArtistInfo(artistName: String) {
        val cleanName = artistName.trim()
        if (cleanName == "Unknown" || cleanName == "<unknown>") return
        
        viewModelScope.launch {
            if (!_isOnlineMode.value) return@launch
            _isFetchingArtistInfo.value = true
            _artistBio.value = null
            _artistDiscography.value = emptyList()
            try {
                val primaryArtist = cleanName
                    .split(Regex("(?i)\\s+(feat\\.?|ft\\.?|featuring|with|&|,|/)\\s+"))
                    .firstOrNull()?.trim() ?: cleanName

                var bioText: String? = null

                // Get artist bio from AudioDB
                try {
                    var response = audioDbService.searchArtist(cleanName)
                    var artist = response.artists?.firstOrNull()
                    if (artist == null && primaryArtist != cleanName) {
                        response = audioDbService.searchArtist(primaryArtist)
                        artist = response.artists?.firstOrNull()
                    }
                    if (artist != null && !artist.biography.isNullOrBlank()) {
                        bioText = artist.biography
                    }
                } catch (e: Exception) {
                    android.util.Log.e("MusicViewModel", "Failed to fetch AudioDB bio", e)
                }

                // Fallback to Wikipedia if AudioDB has no biography
                if (bioText.isNullOrBlank()) {
                    try {
                        withContext(Dispatchers.IO) {
                            val client = okhttp3.OkHttpClient()
                            val url = "https://en.wikipedia.org/api/rest_v1/page/summary/${java.net.URLEncoder.encode(primaryArtist, "UTF-8")}"
                            val request = okhttp3.Request.Builder().url(url).addHeader("User-Agent", "MusicPlayerApp/1.0").build()
                            client.newCall(request).execute().use { resp ->
                                if (resp.isSuccessful) {
                                    val body = resp.body?.string()
                                    if (body != null) {
                                        val gson = com.google.gson.Gson()
                                        val json = gson.fromJson(body, com.google.gson.JsonObject::class.java)
                                        val type = json.get("type")?.asString
                                        val extract = json.get("extract")?.asString
                                        if (type != "disambiguation" && !extract.isNullOrBlank()) {
                                            bioText = extract
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        android.util.Log.e("MusicViewModel", "Failed Wikipedia bio fallback", e)
                    }
                }

                _artistBio.value = bioText ?: "No biography found for this artist."

                // Fetch full discography from ALL available sources (iTunes, AudioDB, MusicBrainz, Local Library)
                val albumList = mutableListOf<com.steel101.musicplayer.network.AudioDbAlbum>()

                // 1. Search iTunes for albums
                try {
                    val itunesResponse1 = itunesService.search(primaryArtist, entity = "album", limit = 100, attribute = "artistTerm")
                    val itunesResponse2 = itunesService.search(primaryArtist, entity = "album", limit = 100)
                    val combinedResults = (itunesResponse1.results ?: emptyList()) + (itunesResponse2.results ?: emptyList())

                    val itunesAlbums = combinedResults
                        .filter { item ->
                            val aName = item.artistName ?: ""
                            aName.contains(primaryArtist, ignoreCase = true) || primaryArtist.contains(aName, ignoreCase = true)
                        }
                        .map { item ->
                            com.steel101.musicplayer.network.AudioDbAlbum(
                                id = item.collectionId?.toString() ?: item.collectionName,
                                title = item.collectionName,
                                artist = item.artistName,
                                year = item.releaseDate?.take(4),
                                thumbUrl = item.artworkUrl100?.replace("100x100bb", "300x300bb")
                            )
                        }
                    albumList.addAll(itunesAlbums)
                } catch (e: Exception) {
                    android.util.Log.e("MusicViewModel", "Failed iTunes discography search", e)
                }

                // 2. Search AudioDB for albums
                try {
                    var response = audioDbService.searchArtist(primaryArtist)
                    var artist = response.artists?.firstOrNull()
                    if (artist == null && primaryArtist != cleanName) {
                        response = audioDbService.searchArtist(cleanName)
                        artist = response.artists?.firstOrNull()
                    }
                    if (artist?.id != null) {
                        val albumsResponse = audioDbService.getAlbums(artist.id)
                        albumsResponse.albums?.let { albumList.addAll(it) }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("MusicViewModel", "Failed AudioDB discography search", e)
                }

                // 3. Search MusicBrainz for releases
                try {
                    val mbSearch = musicBrainzService.searchRelease("artist:\"$primaryArtist\"")
                    val mbReleases = mbSearch.releases?.map { rel ->
                        com.steel101.musicplayer.network.AudioDbAlbum(
                            id = rel.id,
                            title = rel.title,
                            artist = primaryArtist,
                            year = rel.date?.take(4),
                            thumbUrl = null
                        )
                    } ?: emptyList()
                    albumList.addAll(mbReleases)
                } catch (e: Exception) {
                    android.util.Log.e("MusicViewModel", "Failed MusicBrainz discography search", e)
                }

                // 4. Add local library albums for this artist
                val localAlbums = _songs.value
                    .filter { it.artist.contains(primaryArtist, ignoreCase = true) || primaryArtist.contains(it.artist, ignoreCase = true) }
                    .groupBy { it.album }
                    .map { (albumName, songs) ->
                        val sampleSong = songs.firstOrNull()
                        com.steel101.musicplayer.network.AudioDbAlbum(
                            id = albumName,
                            title = albumName,
                            artist = primaryArtist,
                            year = sampleSong?.year?.takeIf { it > 0 }?.toString(),
                            thumbUrl = sampleSong?.albumImageUrl
                        )
                    }
                albumList.addAll(localAlbums)

                // Deduplicate by normalized album title, prioritizing entries with artwork
                val mergedAlbums = albumList
                    .filter { !it.title.isNullOrBlank() }
                    .groupBy { MetadataCleaner.cleanString(it.title ?: "").lowercase() }
                    .map { (_, group) ->
                        group.firstOrNull { !it.thumbUrl.isNullOrBlank() } ?: group.first()
                    }
                    .sortedByDescending { it.year ?: "" }

                _artistDiscography.value = mergedAlbums

            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Failed to fetch artist info", e)
                _artistBio.value = "Failed to load biography. Please check your connection."
            } finally {
                _isFetchingArtistInfo.value = false
            }
        }
    }

    private val _currentQueue = MutableStateFlow<List<Song>>(emptyList())
    val currentQueue: StateFlow<List<Song>> = _currentQueue.asStateFlow()

    private var controllerFuture: ListenableFuture<MediaController>
    private var controller: MediaController? = null
    val player: Player? get() = controller
    
    private val _isVideoMode = mutableStateOf(false)
    val isVideoMode: State<Boolean> = _isVideoMode

    fun playMusicVideo(song: Song) {
        if (!_isOnlineMode.value) return
        
        val currentItem = controller?.currentMediaItem
        val originalLocalId = currentItem?.mediaMetadata?.extras?.getString("original_local_id")
        
        if (_isVideoMode.value && _currentSong.value?.id == song.id) {
            controller?.let { player ->
                val currentPosition = player.currentPosition
                val currentIndex = player.currentMediaItemIndex
                if (currentIndex != -1) {
                    if (originalLocalId != null) {
                        val originalSong = _songs.value.find { it.id.toString() == originalLocalId }
                        if (originalSong != null) {
                            player.replaceMediaItem(currentIndex, originalSong.toMediaItem())
                        } else {
                            player.replaceMediaItem(currentIndex, song.toMediaItem())
                        }
                    } else {
                        player.replaceMediaItem(currentIndex, song.toMediaItem())
                    }
                    player.seekTo(currentIndex, currentPosition)
                    player.prepare()
                    player.play()
                }
            }
            _isVideoMode.value = false
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _isSearching.value = true
            try {
                val query = "${song.artist} - ${song.title} official music video"
                val youtube = ServiceList.YouTube
                val searchExtractor = youtube.getSearchExtractor(query)
                searchExtractor.fetchPage()
                val videoItem = searchExtractor.initialPage.items.filterIsInstance<StreamInfoItem>().firstOrNull()
                if (videoItem != null) {
                    val streamData = resolveStreamUrl(videoItem.url, video = true) ?: return@launch
                    val streamUrl = streamData.url
                    val artworkUrl = streamData.artworkUrl

                    withContext(Dispatchers.Main) {
                        val extras = Bundle().apply {
                            putLong("duration", videoItem.duration * 1000L)
                            putBoolean("is_video", true)
                            if (song.id != -1L) {
                                putString("original_local_id", song.id.toString())
                            } else {
                                originalLocalId?.let { putString("original_local_id", it) }
                            }
                        }
                        val metadata = MediaMetadata.Builder()
                            .setTitle(videoItem.name)
                            .setArtist(videoItem.uploaderName)
                            .setArtworkUri(artworkUrl?.let { Uri.parse(it) } ?: videoItem.thumbnails?.firstOrNull()?.url?.let { Uri.parse(it) })
                            .setExtras(extras)
                            .build()

                        val mediaItem = MediaItem.Builder()
                            .setMediaId("yt_video_${videoItem.url.hashCode()}")
                            .setUri(Uri.parse(streamUrl))
                            .apply { streamData.mimeType?.let { setMimeType(it) } }
                            .setMediaMetadata(metadata)
                            .build()

                        controller?.let { player ->
                            val currentPosition = player.currentPosition
                            val currentIndex = player.currentMediaItemIndex
                            if (currentIndex != -1) {
                                player.replaceMediaItem(currentIndex, mediaItem)
                                player.seekTo(currentIndex, currentPosition)
                            } else {
                                player.setMediaItem(mediaItem)
                            }
                            player.prepare()
                            player.play()
                        }
                        _isVideoMode.value = true
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Failed to play music video for ${song.title}", e)
            } finally {
                _isSearching.value = false
            }
        }
    }

    private var positionUpdateJob: Job? = null
    private var sleepTimerJob: Job? = null
    
    private var currentSongStartTimestamp: Long = 0
    private var currentSongPlayTime: Long = 0
    private var hasCountedPlayForCurrentSong = false

    private val musicBrainzService: MusicBrainzService by lazy {
        Retrofit.Builder()
            .baseUrl("https://musicbrainz.org/ws/2/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(MusicBrainzService::class.java)
    }

    private val audioDbService: AudioDbService by lazy {
        Retrofit.Builder()
            .baseUrl("https://www.theaudiodb.com/api/v1/json/123/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(AudioDbService::class.java)
    }

    private val itunesService: ItunesService by lazy {
        Retrofit.Builder()
            .baseUrl("https://itunes.apple.com/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ItunesService::class.java)
    }

    private val lyricsService: LyricsService by lazy {
        Retrofit.Builder()
            .baseUrl("https://lrclib.net/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(LyricsService::class.java)
    }

    private val neteaseService: NeteaseService by lazy {
        Retrofit.Builder()
            .baseUrl("https://music.163.com/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(NeteaseService::class.java)
    }

    private val acoustIdService: AcoustIdService by lazy {
        Retrofit.Builder()
            .baseUrl("https://api.acoustid.org/v2/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(AcoustIdService::class.java)
    }

    init {
        val sessionToken = SessionToken(context, ComponentName(context, MusicService::class.java))
        controllerFuture = MediaController.Builder(context, sessionToken).buildAsync()
        controllerFuture.addListener({
            controller = controllerFuture.get()
            restorePlaybackState()
            controller?.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    _isPlaying.value = isPlaying
                    if (isPlaying) {
                        currentSongStartTimestamp = System.currentTimeMillis()
                        startPositionUpdates()
                    } else {
                        stopPositionUpdates()
                        updateTotalPlayTime()
                        savePlaybackState()
                    }
                }

                override fun onRepeatModeChanged(repeatMode: Int) { _repeatMode.intValue = repeatMode }
                override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) { _shuffleMode.value = shuffleModeEnabled }

                override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                    _currentMediaItemIndex.intValue = controller?.currentMediaItemIndex ?: 0
                    updateQueue()
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    _currentMediaItemIndex.intValue = controller?.currentMediaItemIndex ?: 0
                    
                    updateTotalPlayTime()
                    
                    val isVideo = mediaItem?.mediaMetadata?.extras?.getBoolean("is_video") ?: false
                    _isVideoMode.value = isVideo || mediaItem?.mediaId?.startsWith("yt_video") == true

                    if (_isRadioMode.value && controller != null) {
                        val currentQueue = controller?.mediaItemCount ?: 0
                        val currentIndex = controller?.currentMediaItemIndex ?: 0
                        if (currentIndex >= currentQueue - 2) {
                            fetchNextRadioItems()
                        }
                    }

                    val currentMediaId = mediaItem?.mediaId
                    val song = _songs.value.find { it.id.toString() == currentMediaId }
                    
                    currentSongPlayTime = 0
                    hasCountedPlayForCurrentSong = false
                    currentSongStartTimestamp = if (_isPlaying.value) System.currentTimeMillis() else 0
                    
                    _currentSong.value = song ?: if (currentMediaId?.startsWith("yt") == true) {
                        Song(
                            id = -1,
                            title = mediaItem?.mediaMetadata?.title?.toString() ?: "Unknown",
                            artist = mediaItem?.mediaMetadata?.artist?.toString() ?: "Unknown artist",
                            album = "YouTube",
                            duration = mediaItem?.mediaMetadata?.extras?.getLong("duration") ?: 0L,
                            uri = mediaItem?.localConfiguration?.uri ?: Uri.EMPTY,
                            albumId = -1,
                            trackNumber = 0,
                            year = 0,
                            path = "",
                            filename = "",
                            albumImageUrl = mediaItem?.mediaMetadata?.artworkUri?.toString()
                        )
                    } else null

                    _backImageUrl.value = song?.backImageUrl
                    _currentLyrics.value = emptyList()
                    if (song != null) {
                        fetchLyrics(song)
                        updateDominantColor(context, song)
                        savePlaybackState()
                    } else if (_currentSong.value != null) {
                         updateDominantColor(context, _currentSong.value!!)
                    }
                    
                    viewModelScope.launch {
                        delay(300)
                        val commandFuture = controller?.sendCustomCommand(SessionCommand("GET_AUDIO_SESSION_ID", Bundle.EMPTY), Bundle.EMPTY)
                        commandFuture?.addListener({
                                try {
                                    val result = commandFuture.get()
                                    val sessionId = result.extras.getInt("audio_session_id")
                                    if (sessionId != 0 && sessionId != _audioSessionId.intValue) {
                                        _audioSessionId.intValue = sessionId
                                        setupVisualizer(sessionId)
                                    }
                                } catch (e: Exception) {
                                    android.util.Log.e("MusicViewModel", "Failed to get session ID", e)
                                }
                            }, MoreExecutors.directExecutor())
                    }
                }
            })

            setEqEnabled(_eqEnabled.value)
            _eqBands.value.forEach { (band, level) -> setEqBand(band, level) }
            setBassBoost(_bassBoostStrength.value)
            setVirtualizer(_virtualizerStrength.value)
            setCrossfadeDuration(_crossfadeDuration.value)
            setLimiterEnabled(_limiterEnabled.value)
            setSkipSilenceEnabled(_skipSilenceEnabled.value)
            setReverbPreset(_reverbPreset.value)
            setReplayGainEnabled(_replayGainEnabled.value)
            setPlaybackSpeed(_playbackSpeed.value)
            setPlaybackPitch(_playbackPitch.value)

            viewModelScope.launch {
                delay(1000)
                val commandFuture = controller?.sendCustomCommand(SessionCommand("GET_AUDIO_SESSION_ID", Bundle.EMPTY), Bundle.EMPTY)
                commandFuture?.addListener({
                        try {
                            val result = commandFuture.get()
                            val sessionId = result.extras.getInt("audio_session_id")
                            if (sessionId != 0) {
                                _audioSessionId.intValue = sessionId
                                setupVisualizer(sessionId)
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("MusicViewModel", "Failed to get initial session ID", e)
                        }
                    }, MoreExecutors.directExecutor())
            }
        }, MoreExecutors.directExecutor())

        loadSongs()
        loadPlaylists()
        loadSmartPlaylists()
        loadExcludedFolders()
        if (_isAppTranslationEnabled.value) {
            translateAppStrings()
        }
    }

    private fun updateTotalPlayTime() {
        val song = _currentSong.value ?: return
        if (currentSongStartTimestamp > 0 && _isPlaying.value) {
            val now = System.currentTimeMillis()
            val sessionTime = now - currentSongStartTimestamp
            currentSongPlayTime += sessionTime
            currentSongStartTimestamp = now
            
            viewModelScope.launch {
                repository.addPlayTime(song, sessionTime)
                _songs.value = _songs.value.map {
                    if (it.id == song.id) it.copy(totalPlayTimeMs = it.totalPlayTimeMs + sessionTime) else it
                }
            }
        }
    }

    private fun checkPlayCount(song: Song, positionMs: Long) {
        if (!hasCountedPlayForCurrentSong && song.duration > 0) {
            val progress = positionMs.toFloat() / song.duration
            if (progress >= 0.75f) {
                hasCountedPlayForCurrentSong = true
                recordPlay(song)
            }
        }
    }

    private fun updateDominantColor(context: Context, song: Song) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val albumArtUri = if (song.hasEmbeddedArt) {
                    ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), song.albumId)
                } else {
                    song.albumImageUrl?.let { Uri.parse(it) }
                }

                if (albumArtUri != null) {
                    val inputStream = context.contentResolver.openInputStream(albumArtUri)
                    val bitmap = BitmapFactory.decodeStream(inputStream)
                    if (bitmap != null) {
                        Palette.from(bitmap).generate { palette ->
                            val color = palette?.getDarkVibrantColor(0xFF1C1B1F.toInt())
                                ?: palette?.getDominantColor(0xFF1C1B1F.toInt())
                                ?: 0xFF1C1B1F.toInt()
                            _dominantColor.intValue = color
                        }
                    }
                } else {
                    _dominantColor.intValue = 0xFF1C1B1F.toInt()
                }
            } catch (e: Exception) {
                _dominantColor.intValue = 0xFF1C1B1F.toInt()
            }
        }
    }

    private fun recordPlay(song: Song) {
        viewModelScope.launch {
            repository.recordPlay(song)
            _songs.value = _songs.value.map {
                if (it.id == song.id) it.copy(playCount = it.playCount + 1, lastPlayed = System.currentTimeMillis()) else it
            }
        }
    }

    fun startSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        _sleepTimerMillis.longValue = minutes * 60 * 1000L
        sleepTimerJob = viewModelScope.launch {
            var fadeStarted = false

            while (_sleepTimerMillis.longValue > 0) {
                delay(1000)
                _sleepTimerMillis.longValue -= 1000

                if (!_sleepTimerFinishSong.value && _sleepTimerMillis.longValue <= 30000 && !fadeStarted && controller?.isPlaying == true) {
                    fadeStarted = true
                    sendEqCommand("FADE_OUT", Bundle().apply { putInt("duration", 30000) })
                }
            }

            if (_sleepTimerFinishSong.value) {
                val targetMediaId = controller?.currentMediaItem?.mediaId
                if (targetMediaId != null) {
                    while (controller?.currentMediaItem?.mediaId == targetMediaId && controller?.isPlaying == true) {
                        val duration = controller?.duration ?: 0L
                        val position = controller?.currentPosition ?: 0L
                        val remaining = duration - position

                        if (duration > 30000 && remaining < 20000 && !fadeStarted) {
                            fadeStarted = true
                            sendEqCommand("FADE_OUT", Bundle().apply { putInt("duration", 20000) })
                        }
                        delay(1000)
                    }
                }
            }

            stop()
        }
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        _sleepTimerMillis.longValue = 0
    }

    fun toggleFavorite(song: Song) {
        viewModelScope.launch {
            repository.toggleFavorite(song)
            val updatedSong = song.copy(isFavorite = !song.isFavorite)
            _songs.value = _songs.value.map { if (it.id == song.id) updatedSong else it }
            if (_currentSong.value?.id == song.id) {
                _currentSong.value = updatedSong
            }
        }
    }

    private fun loadPlaylists() {
        viewModelScope.launch {
            val dbPlaylists = repository.getPlaylists()
            val userSmartPlaylists = repository.metadataDao.getAllSmartPlaylists()
            
            val hardcodedSmartPlaylists = listOf(
                PlaylistEntity(id = -1, name = "On Repeat"),
                PlaylistEntity(id = -2, name = "The Time Machine"),
                PlaylistEntity(id = -3, name = "New Discoveries"),
                PlaylistEntity(id = -4, name = "Vibe: Energetic"),
                PlaylistEntity(id = -5, name = "Vibe: Chill"),
                PlaylistEntity(id = -6, name = "Vibe: Party")
            )
            
            val mappedUserSmart = userSmartPlaylists.map { 
                PlaylistEntity(id = -1000 - it.id, name = it.name)
            }
            
            _playlists.value = hardcodedSmartPlaylists + mappedUserSmart + dbPlaylists
        }
    }

    fun createPlaylist(name: String) {
        viewModelScope.launch {
            repository.createPlaylist(name)
            loadPlaylists()
        }
    }

    fun addSongToPlaylist(playlistId: Long, song: Song) {
        viewModelScope.launch {
            repository.addSongToPlaylist(playlistId, song.path)
        }
    }

    fun deletePlaylist(playlist: PlaylistEntity) {
        viewModelScope.launch {
            repository.deletePlaylist(playlist)
            loadPlaylists()
            if (_selectionState.value.playlist?.id == playlist.id) {
                setView(View.PLAYLISTS)
            }
        }
    }

    fun setView(view: View, artist: String? = null, album: String? = null, playlist: PlaylistEntity? = null, genre: String? = null, decade: Int? = null) {
        viewModelScope.launch {
            val paths = if (view == View.PLAYLIST_DETAIL && playlist != null) {
                repository.getSongsInPlaylist(playlist.id)
            } else {
                emptyList()
            }
            _selectionState.value = SelectionState(view, artist, album, playlist, genre, decade, paths)
        }
    }

    private fun startPositionUpdates() {
        positionUpdateJob?.cancel()
        positionUpdateJob = viewModelScope.launch {
            var updateCount = 0
            while (true) {
                val pos = controller?.currentPosition ?: 0L
                _playbackPosition.longValue = pos

                val current = _currentSong.value
                if (current != null && current.id == -1L && current.duration <= 0L) {
                    val playerDuration = controller?.duration ?: 0L
                    if (playerDuration > 0 && playerDuration != C.TIME_UNSET) {
                        _currentSong.value = current.copy(duration = playerDuration)
                    }
                }
                
                _currentSong.value?.let { checkPlayCount(it, pos) }
                
                updateCount++
                if (updateCount >= 50) {
                    updateCount = 0
                    updateTotalPlayTime()
                    savePlaybackState()
                }
                delay(100)
            }
        }
    }

    private fun stopPositionUpdates() {
        positionUpdateJob?.cancel()
    }

    private fun savePlaybackState() {
        val current = _currentSong.value ?: return
        val currentQueue = _songs.value
        val queueIds = currentQueue.map { it.id }.joinToString(",")
        val position = controller?.currentPosition ?: 0L
        
        sharedPrefs.edit()
            .putLong("last_song_id", current.id)
            .putString("last_queue_ids", queueIds)
            .putLong("last_playback_position", position)
            .apply()
    }

    private fun restorePlaybackState() {
        val lastSongId = sharedPrefs.getLong("last_song_id", -1L)
        if (lastSongId == -1L) return
        
        val lastPosition = sharedPrefs.getLong("last_playback_position", 0L)
        val lastQueueStr = sharedPrefs.getString("last_queue_ids", "") ?: ""
        
        viewModelScope.launch {
            try {
                val songList = _songs.first { it.isNotEmpty() }
                if (controller != null && controller?.currentMediaItem == null) {
                    val queueIds = lastQueueStr.split(",").mapNotNull { it.toLongOrNull() }
                    val restoredQueue = if (queueIds.isNotEmpty()) {
                        queueIds.mapNotNull { id -> songList.find { it.id == id } }
                    } else {
                        songList
                    }
                    
                    if (restoredQueue.isNotEmpty()) {
                        val targetSong = restoredQueue.find { it.id == lastSongId } ?: restoredQueue.first()
                        val startIndex = restoredQueue.indexOfFirst { it.id == targetSong.id }.coerceAtLeast(0)
                        
                        val mediaItems = restoredQueue.map { item ->
                            val albumArtUri = if (item.hasEmbeddedArt) {
                                ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), item.albumId)
                            } else {
                                item.albumImageUrl?.let { Uri.parse(it) }
                            }

                            val metadata = MediaMetadata.Builder()
                                .setTitle(item.title)
                                .setArtist(item.artist)
                                .setAlbumTitle(item.album)
                                .setArtworkUri(albumArtUri)
                                .build()

                            MediaItem.Builder()
                                .setMediaId(item.id.toString())
                                .setUri(item.uri)
                                .setMediaMetadata(metadata)
                                .build()
                        }
                        
                        controller?.setMediaItems(mediaItems, startIndex, lastPosition)
                        controller?.prepare()
                        
                        _currentSong.value = targetSong
                        _playbackPosition.longValue = lastPosition
                        updateDominantColor(context, targetSong)
                        fetchLyrics(targetSong)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Failed to restore state", e)
            }
        }
    }

    private fun fetchLyrics(song: Song) {
        viewModelScope.launch {
            try {
                val localFile = File(context.filesDir, "lyrics_${song.id}.lrc")
                if (localFile.exists()) {
                    val lrcText = localFile.readText()
                    _currentLyrics.value = parseLrc(lrcText)
                    if (_isTranslationEnabled.value) {
                        translateLyrics()
                    }
                    return@launch
                }

                if (!song.lyrics.isNullOrBlank()) {
                    _currentLyrics.value = parseLrc(song.lyrics)
                    if (_isTranslationEnabled.value) {
                        translateLyrics()
                    }
                    return@launch
                }

                if (!_isOnlineMode.value) return@launch
                var lrcText: String? = null
                var isSynced = false
                val cleanAlbum = if (song.album == "Unknown" || song.album.contains(".mp3", ignoreCase = true)) null else song.album
                
                try {
                    val response = lyricsService.getLyrics(
                        song.title, 
                        song.artist, 
                        cleanAlbum, 
                        (song.duration / 1000).toInt(),
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"
                    )
                    lrcText = response.syncedLyrics ?: response.plainLyrics
                    isSynced = response.syncedLyrics != null
                } catch (e: Exception) {
                    val searchResponse = lyricsService.searchLyrics(
                        "${song.artist} ${song.title}",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"
                    )
                    val match = searchResponse.firstOrNull { it.syncedLyrics != null || it.plainLyrics != null }
                    lrcText = match?.syncedLyrics ?: match?.plainLyrics
                    isSynced = match?.syncedLyrics != null
                }

                if (lrcText == null || !isSynced) {
                    try {
                        val searchResponse = neteaseService.search("${song.artist} ${song.title}")
                        val neteaseSong = searchResponse.result?.songs?.firstOrNull()
                        if (neteaseSong != null) {
                            val lyricResponse = neteaseService.getLyrics(neteaseSong.id)
                            val neteaseLrc = lyricResponse.lrc?.lyric
                            if (neteaseLrc != null) {
                                val netEaseIsSynced = neteaseLrc.contains(Regex("""\[\d{2}:\d{2}"""))
                                if (netEaseIsSynced || lrcText == null) {
                                    lrcText = neteaseLrc
                                }
                            }
                        }
                    } catch (e: Exception) {}
                }
                
                if (lrcText != null) {
                    _currentLyrics.value = parseLrc(lrcText)
                    if (_isTranslationEnabled.value) {
                        translateLyrics()
                    }
                }
            } catch (e: Exception) {
                _currentLyrics.value = emptyList()
            }
        }
    }

    fun saveSyncedLyrics(song: Song, lrcText: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val localFile = File(context.filesDir, "lyrics_${song.id}.lrc")
                localFile.writeText(lrcText)

                val updatedSong = song.copy(lyrics = lrcText)
                repository.saveMetadata(updatedSong, isManual = true)
                performTagWrite(updatedSong)

                withContext(Dispatchers.Main) {
                    _currentLyrics.value = parseLrc(lrcText)
                    _songs.value = _songs.value.map { if (it.id == song.id) updatedSong else it }
                    if (_currentSong.value?.id == song.id) {
                        _currentSong.value = updatedSong
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Failed to save synced lyrics", e)
            }
        }
    }

    fun deleteSyncedLyrics(song: Song) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val localFile = File(context.filesDir, "lyrics_${song.id}.lrc")
                if (localFile.exists()) {
                    localFile.delete()
                }
                withContext(Dispatchers.Main) {
                    fetchLyrics(song)
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Failed to delete synced lyrics", e)
            }
        }
    }

    private fun parseLrc(lrc: String): List<LyricLine> {
        val lines = mutableListOf<LyricLine>()
        val regex = Regex("""\[(\d{2}):(\d{2})[.:](\d{2,3})\](.*)""")
        
        lrc.split("\n").forEach { line ->
            val match = regex.find(line)
            if (match != null) {
                val min = match.groupValues[1].toLong()
                val sec = match.groupValues[2].toLong()
                val msStr = match.groupValues[3]
                val ms = if (msStr.length == 2) msStr.toLong() * 10 else msStr.toLong()
                val time = (min * 60 * 1000) + (sec * 1000) + ms
                val text = match.groupValues[4].trim()
                if (text.isNotEmpty()) {
                    lines.add(LyricLine(time, text))
                }
            }
        }
        
        if (lines.isEmpty() && lrc.isNotBlank()) {
            return lrc.split("\n")
                .filter { it.trim().isNotEmpty() && !it.startsWith("[") }
                .map { LyricLine(0, it.trim()) }
        }
        
        return lines.sortedBy { it.timeMs }
    }

    fun toggleLyrics() { _showLyrics.value = !_showLyrics.value }

    fun loadSongs() {
        viewModelScope.launch {
            _isRefreshing.value = true
            try {
                val fetchedSongs = repository.getSongs(_ignoreNoMedia.value)
                _songs.value = fetchedSongs.filter { !it.isHidden }
                
                enrichmentJob?.cancel()
                enrichmentJob = viewModelScope.launch {
                    if (_isAutoTagEnabled.value) {
                        fetchedSongs.filter { song ->
                            !song.hasEmbeddedArt && song.albumImageUrl != null
                        }.forEach { song ->
                            performTagWrite(song)
                            delay(500)
                        }
                    }

                    fetchedSongs.filter { song ->
                        if (song.manualOverride) return@filter false
                        val needsAlbumArt = !song.hasEmbeddedArt && song.albumImageUrl == null
                        val needsArtistArt = song.artistImageUrl == null
                        val needsYear = song.year == 0
                        val needsGenre = song.genre == null
                        val hasBasicInfo = song.artist != "Unknown" && song.artist != "Unknown Artist"
                        (needsAlbumArt || needsArtistArt || needsYear || needsGenre) && hasBasicInfo
                    }.forEach { song ->
                        enrichMetadata(song)
                        delay(1100)
                    }
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun manualRescan() {
        viewModelScope.launch {
            repository.scanMusicFolder()
            delay(2000)
            loadSongs()
        }
    }

    private val _isTranslationEnabled = MutableStateFlow(sharedPrefs.getBoolean("lyrics_translation", false))
    val isTranslationEnabled: StateFlow<Boolean> = _isTranslationEnabled.asStateFlow()

    fun setTranslationEnabled(enabled: Boolean) {
        _isTranslationEnabled.value = enabled
        sharedPrefs.edit().putBoolean("lyrics_translation", enabled).apply()
        if (enabled && _currentLyrics.value.isNotEmpty() && _currentLyrics.value.all { it.translatedText == null }) {
            translateLyrics()
        }
    }

    private fun translateLyrics() {
        val originalLyrics = _currentLyrics.value
        if (originalLyrics.isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val textToTranslate = originalLyrics.joinToString("\n") { it.text }
                val targetLang = java.util.Locale.getDefault().language
                
                val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$targetLang&dt=t&q=${java.net.URLEncoder.encode(textToTranslate, "UTF-8")}"
                
                val request = okhttp3.Request.Builder().url(url).build()
                val client = okhttp3.OkHttpClient()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@launch
                    val body = response.body?.string() ?: return@launch
                    
                    val jsonArray = com.google.gson.JsonParser.parseString(body).asJsonArray
                    val translations = jsonArray.get(0).asJsonArray
                    val fullTranslatedText = StringBuilder()
                    for (i in 0 until translations.size()) {
                        fullTranslatedText.append(translations.get(i).asJsonArray.get(0).asString)
                    }
                    
                    val translatedLines = fullTranslatedText.toString().split("\n")
                    
                    withContext(Dispatchers.Main) {
                        val updatedLyrics = originalLyrics.mapIndexed { index, line ->
                            line.copy(translatedText = translatedLines.getOrNull(index))
                        }
                        _currentLyrics.value = updatedLyrics
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Translation failed", e)
            }
        }
    }

    private val _replayGainEnabled = MutableStateFlow(sharedPrefs.getBoolean("replay_gain_enabled", false))
    val replayGainEnabled: StateFlow<Boolean> = _replayGainEnabled.asStateFlow()

    fun setReplayGainEnabled(enabled: Boolean) {
        _replayGainEnabled.value = enabled
        sharedPrefs.edit().putBoolean("replay_gain_enabled", enabled).apply()
        sendEqCommand("SET_REPLAYGAIN_ENABLED", Bundle().apply { putBoolean("enabled", enabled) })
    }
    private val _gaplessPlaybackEnabled = MutableStateFlow(sharedPrefs.getBoolean("gapless_playback", true))
    val gaplessPlaybackEnabled: StateFlow<Boolean> = _gaplessPlaybackEnabled.asStateFlow()

    fun setGaplessPlaybackEnabled(enabled: Boolean) {
        _gaplessPlaybackEnabled.value = enabled
        sharedPrefs.edit().putBoolean("gapless_playback", enabled).apply()
        sendEqCommand("SET_GAPLESS_ENABLED", Bundle().apply { putBoolean("enabled", enabled) })
    }

    fun playPreview(title: String, artist: String) {
        if (title.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // First check local library
                val localSong = _songs.value.firstOrNull { song ->
                    song.title.equals(title, ignoreCase = true) &&
                            (song.artist.contains(artist, ignoreCase = true) || artist.contains(song.artist, ignoreCase = true))
                } ?: _songs.value.firstOrNull { song ->
                    MetadataCleaner.cleanString(song.title).equals(MetadataCleaner.cleanString(title), ignoreCase = true) &&
                            MetadataCleaner.cleanString(song.artist).contains(MetadataCleaner.cleanString(artist), ignoreCase = true)
                }

                if (localSong != null) {
                    withContext(Dispatchers.Main) {
                        playSong(localSong)
                        android.widget.Toast.makeText(context, "Playing local song: ${localSong.title}", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }

                if (!_isOnlineMode.value) {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(context, "Online features disabled", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Loading track: $title...", android.widget.Toast.LENGTH_SHORT).show()
                }

                val youtube = ServiceList.YouTube
                val cleanArtist = artist.split(Regex("(?i)\\s+(feat\\.?|ft\\.?|featuring|with|&|,|/)\\s+")).firstOrNull()?.trim() ?: artist
                var searchExtractor = youtube.getSearchExtractor("$cleanArtist - $title")
                searchExtractor.fetchPage()

                var videoItem = searchExtractor.initialPage.items.filterIsInstance<StreamInfoItem>().firstOrNull()
                if (videoItem == null) {
                    searchExtractor = youtube.getSearchExtractor("$artist - $title")
                    searchExtractor.fetchPage()
                    videoItem = searchExtractor.initialPage.items.filterIsInstance<StreamInfoItem>().firstOrNull()
                }
                if (videoItem == null) {
                    searchExtractor = youtube.getSearchExtractor("$title $cleanArtist")
                    searchExtractor.fetchPage()
                    videoItem = searchExtractor.initialPage.items.filterIsInstance<StreamInfoItem>().firstOrNull()
                }
                if (videoItem == null) {
                    searchExtractor = youtube.getSearchExtractor(title)
                    searchExtractor.fetchPage()
                    videoItem = searchExtractor.initialPage.items.filterIsInstance<StreamInfoItem>().firstOrNull()
                }

                if (videoItem != null) {
                    withContext(Dispatchers.Main) {
                        playYoutubePreview(videoItem, forceAudio = true)
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(context, "Track not found online", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Failed to play preview for $title", e)
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Error playing track: ${e.localizedMessage}", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun playYoutubePreview(item: StreamInfoItem, forceAudio: Boolean = false) {
        if (!_isOnlineMode.value) return
        _isRadioMode.value = false
        val isVideo = if (forceAudio) false else !_ytSearchSourceMusic.value
        playYoutubeStream(item, clearQueue = true, isVideo = isVideo)
    }

    fun startYoutubeRadio(song: Song) {
        if (!_isOnlineMode.value) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val query = "${song.title} ${song.artist}"
                val youtube = ServiceList.YouTube
                
                val searchExtractor = if (_ytSearchSourceMusic.value) {
                    try {
                        val qh = youtube.searchQHFactory.fromQuery(query, listOf("music_songs"), "")
                        youtube.getSearchExtractor(qh)
                    } catch (e: Exception) {
                        youtube.getSearchExtractor(query)
                    }
                } else {
                    youtube.getSearchExtractor(query)
                }
                searchExtractor.fetchPage()
                val result = searchExtractor.initialPage.items.filterIsInstance<StreamInfoItem>()
                    .firstOrNull { 
                        if (_ytSearchSourceMusic.value) {
                            it.streamType == StreamType.AUDIO_STREAM || it.streamType == StreamType.VIDEO_STREAM
                        } else true
                    }
                
                if (result != null) {
                    _isRadioMode.value = true
                    lastRadioVideoUrl = result.url
                    playYoutubeStream(result, clearQueue = true)
                    fetchNextRadioItems()
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Failed to start radio", e)
            }
        }
    }

    fun startYoutubeRadio(item: StreamInfoItem, forceAudio: Boolean = false) {
        if (!_isOnlineMode.value) return
        _isRadioMode.value = true
        lastRadioVideoUrl = item.url
        playYoutubeStream(item, clearQueue = true, isVideo = if (forceAudio) false else !_ytSearchSourceMusic.value)
        fetchNextRadioItems()
    }

    private fun fetchNextRadioItems() {
        val url = lastRadioVideoUrl ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val youtube = ServiceList.YouTube
                val streamExtractor = youtube.getStreamExtractor(url)
                streamExtractor.fetchPage()
                
                val relatedItems = streamExtractor.relatedItems?.items?.filterIsInstance<StreamInfoItem>()?.filter {
                    if (_ytSearchSourceMusic.value) {
                        it.streamType == StreamType.AUDIO_STREAM || it.streamType == StreamType.VIDEO_STREAM
                    } else true
                } ?: emptyList()
                relatedItems.take(5).forEach { item ->
                    addYoutubeStreamToQueue(item)
                }

                relatedItems.take(5).lastOrNull()?.let {
                    lastRadioVideoUrl = it.url
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Failed to fetch radio items", e)
            }
        }
    }

    private fun playYoutubeStream(item: StreamInfoItem, clearQueue: Boolean = false, isVideo: Boolean = false) {
        if (isVideo) {
            android.widget.Toast.makeText(context, "Opening video...", android.widget.Toast.LENGTH_SHORT).show()
        }
        viewModelScope.launch(Dispatchers.IO) {
            val streamData = resolveStreamUrl(item.url, video = isVideo)
            if (streamData == null) {
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Could not resolve stream for ${item.name}", android.widget.Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            val streamUrl = streamData.url
            val artworkUrl = streamData.artworkUrl

            withContext(Dispatchers.Main) {
                val extras = Bundle().apply {
                    putLong("duration", item.duration * 1000L)
                    putBoolean("is_video", isVideo)
                }
                val metadata = MediaMetadata.Builder()
                    .setTitle(item.name)
                    .setArtist(item.uploaderName)
                    .setArtworkUri(artworkUrl?.let { Uri.parse(it) } ?: item.thumbnails?.firstOrNull()?.url?.let { Uri.parse(it) })
                    .setExtras(extras)
                    .build()

                val mediaItem = MediaItem.Builder()
                    .setMediaId("yt_${item.url.hashCode()}")
                    .setUri(Uri.parse(streamUrl))
                    .apply { streamData.mimeType?.let { setMimeType(it) } }
                    .setMediaMetadata(metadata)
                    .build()

                controller?.let { player ->
                    if (clearQueue) {
                        player.stop()
                        player.setMediaItem(mediaItem)
                    } else {
                        player.addMediaItem(mediaItem)
                    }
                    player.prepare()
                    player.play()
                }
                
                _currentSong.value = Song(
                    id = -1,
                    title = item.name,
                    artist = item.uploaderName ?: "Unknown",
                    album = "YouTube",
                    duration = item.duration * 1000L,
                    uri = Uri.parse(streamUrl),
                    albumId = -1,
                    trackNumber = 0,
                    year = 0,
                    path = "",
                    filename = "",
                    albumImageUrl = artworkUrl ?: item.thumbnails?.firstOrNull()?.url,
                    isVideo = isVideo
                )
                _isVideoMode.value = isVideo
            }
        }
    }

    private fun addYoutubeStreamToQueue(item: StreamInfoItem) {
        viewModelScope.launch(Dispatchers.IO) {
            val streamData = resolveStreamUrl(item.url) ?: return@launch
            val streamUrl = streamData.url
            val artworkUrl = streamData.artworkUrl

            withContext(Dispatchers.Main) {
                val extras = Bundle().apply {
                    putLong("duration", item.duration * 1000L)
                }
                val metadata = MediaMetadata.Builder()
                    .setTitle(item.name)
                    .setArtist(item.uploaderName)
                    .setArtworkUri(artworkUrl?.let { Uri.parse(it) } ?: item.thumbnails?.firstOrNull()?.url?.let { Uri.parse(it) })
                    .setExtras(extras)
                    .build()

                val mediaItem = MediaItem.Builder()
                    .setMediaId("yt_${item.url.hashCode()}")
                    .setUri(Uri.parse(streamUrl))
                    .setMediaMetadata(metadata)
                    .build()

                controller?.addMediaItem(mediaItem)
            }
        }
    }

    private data class ResolvedStream(
        val url: String,
        val artworkUrl: String?,
        val mimeType: String? = null
    )

    private suspend fun resolveStreamUrl(url: String, video: Boolean = false): ResolvedStream? {
        return try {
            val youtube = ServiceList.YouTube
            val streamExtractor = youtube.getStreamExtractor(url)
            streamExtractor.fetchPage()
            val artworkUrl = streamExtractor.thumbnails?.firstOrNull()?.url
            
            if (video) {
                val videoStream = streamExtractor.videoStreams
                    .filter { it.format?.suffix?.contains("mp4") == true }
                    .maxByOrNull { it.bitrate }
                    ?: streamExtractor.videoStreams.maxByOrNull { it.bitrate }
                
                if (videoStream?.url != null) {
                    ResolvedStream(videoStream.url!!, artworkUrl)
                } else {
                    val hlsUrl = try { streamExtractor.hlsUrl } catch (e: Exception) { null }
                    if (!hlsUrl.isNullOrEmpty()) {
                        ResolvedStream(hlsUrl, artworkUrl, MimeTypes.APPLICATION_M3U8)
                    } else {
                        val videoOnlyStream = streamExtractor.videoOnlyStreams
                            .filter { it.url != null && (it.format?.suffix?.contains("mp4") == true || it.codec?.contains("avc", ignoreCase = true) == true) }
                            .maxByOrNull { it.bitrate }
                            ?: streamExtractor.videoOnlyStreams.filter { it.url != null }.maxByOrNull { it.bitrate }
                        
                        if (videoOnlyStream?.url != null) {
                            ResolvedStream(videoOnlyStream.url!!, artworkUrl)
                        } else {
                            val audioStream = streamExtractor.audioStreams.maxByOrNull { it.bitrate }
                            if (audioStream?.url != null) {
                                ResolvedStream(audioStream.url!!, artworkUrl)
                            } else null
                        }
                    }
                }
            } else {
                val audioStream = streamExtractor.audioStreams
                    .filter { it.format?.suffix?.contains("m4a") == true }
                    .maxByOrNull { it.bitrate }
                    ?: streamExtractor.audioStreams.maxByOrNull { it.bitrate }
                
                if (audioStream?.url != null) {
                    ResolvedStream(audioStream.url!!, artworkUrl)
                } else {
                    val fallbackStream = streamExtractor.videoStreams.minByOrNull { it.bitrate }
                        ?: streamExtractor.videoOnlyStreams.minByOrNull { it.bitrate }
                    if (fallbackStream?.url != null) {
                        ResolvedStream(fallbackStream.url!!, artworkUrl)
                    } else null
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("MusicViewModel", "Failed to resolve stream URL for $url", e)
            null
        }
    }

    suspend fun enrichMetadata(song: Song, forcedAlbumArt: String? = null) {
        if (!_isOnlineMode.value && forcedAlbumArt == null) return
        try {
            val cleanTitle = MetadataCleaner.cleanString(song.title)
            val cleanArtist = MetadataCleaner.cleanString(song.artist)
            
            var title = song.title
            var artist = song.artist
            var album = song.album
            var year = song.year
            var genre = song.genre
            var artistMbid = song.artistMbid
            var albumMbid = song.albumMbid
            var albumImageUrl = forcedAlbumArt ?: song.albumImageUrl
            var artistImageUrl = song.artistImageUrl
            var backImageUrl = song.backImageUrl

            try {
                var query = "recording:\"$cleanTitle\" AND artist:\"$cleanArtist\""
                var response = musicBrainzService.searchRecording(query)
                var recording = response.recordings?.find { res ->
                    val resTitle = MetadataCleaner.normalizeForComparison(res.title ?: "")
                    val targetTitle = MetadataCleaner.normalizeForComparison(cleanTitle)
                    resTitle.contains(targetTitle) || targetTitle.contains(resTitle)
                } ?: response.recordings?.firstOrNull()

                if (recording == null) {
                    query = "recording:\"$cleanTitle\""
                    response = musicBrainzService.searchRecording(query)
                    recording = response.recordings?.find { res ->
                        val resArtist = res.artistCredit?.firstOrNull()?.artist?.name ?: ""
                        resArtist.contains(cleanArtist, ignoreCase = true) || cleanArtist.contains(resArtist, ignoreCase = true)
                    }
                }

                if (recording != null) {
                    if (title.contains("unknown", ignoreCase = true) || title.contains(".mp3", ignoreCase = true)) {
                        title = recording.title
                    }
                    if (artist.contains("unknown", ignoreCase = true)) {
                        artist = recording.artistCredit?.firstOrNull()?.artist?.name ?: artist
                    }
                    
                    artistMbid = recording.artistCredit?.firstOrNull()?.artist?.id
                    
                    if (genre == null) {
                        genre = recording.tags?.maxByOrNull { it.count }?.name?.replaceFirstChar { it.uppercase() }
                    }

                    val release = recording.releases?.firstOrNull()
                    if (release != null) {
                        if (album.contains("unknown", ignoreCase = true)) {
                            album = release.title
                        }
                        albumMbid = release.id
                        year = release.date?.take(4)?.toIntOrNull() ?: year
                        
                        if (albumImageUrl == null) {
                            albumImageUrl = "https://coverartarchive.org/release/$albumMbid/front"
                            backImageUrl = "https://coverartarchive.org/release/$albumMbid/back"
                        }
                    }
                }
            } catch (e: Exception) {}

            if (albumImageUrl == null || genre == null || year == 0) {
                try {
                    val itunesResponse = itunesService.search("$cleanArtist $cleanTitle", entity = "musicTrack", limit = 1)
                    val result = itunesResponse.results?.firstOrNull()
                    if (result != null) {
                        if (albumImageUrl == null) albumImageUrl = result.artworkUrl100?.replace("100x100bb", "1000x1000bb")
                        if (genre == null) genre = result.primaryGenreName
                        if (year == 0) year = result.releaseDate?.take(4)?.toIntOrNull() ?: 0
                        if (album.contains("unknown", ignoreCase = true)) {
                            album = result.collectionName ?: album
                        }
                    }
                } catch (e: Exception) {}
            }

            if (artistImageUrl == null) {
                try {
                    val response = audioDbService.searchArtist(cleanArtist)
                    val artistInfo = response.artists?.firstOrNull { 
                        it.name?.lowercase() == cleanArtist.lowercase() 
                    } ?: response.artists?.firstOrNull()
                    
                    artistImageUrl = artistInfo?.thumbUrl ?: artistInfo?.fanartUrl
                } catch (e: Exception) {}

                if (artistImageUrl == null) {
                    try {
                        val itunesResponse = itunesService.search(cleanArtist, entity = "musicTrack", limit = 1)
                        val result = itunesResponse.results?.firstOrNull()
                        if (result != null) {
                            artistImageUrl = result.artworkUrl100?.replace("100x100bb", "1000x1000bb")
                        }
                    } catch (e: Exception) {}
                }
            }

            val hasChanged = title != song.title || artist != song.artist || album != song.album || 
                             year != song.year || genre != song.genre || artistMbid != song.artistMbid || 
                             albumMbid != song.albumMbid || artistImageUrl != song.artistImageUrl || 
                             albumImageUrl != song.albumImageUrl || backImageUrl != song.backImageUrl ||
                             forcedAlbumArt != null

            if (hasChanged) {
                val updatedSong = song.copy(
                    title = title,
                    artist = artist,
                    album = album,
                    year = year,
                    genre = genre,
                    artistMbid = artistMbid,
                    albumMbid = albumMbid,
                    albumImageUrl = albumImageUrl,
                    artistImageUrl = artistImageUrl,
                    backImageUrl = backImageUrl,
                    manualOverride = forcedAlbumArt != null || song.manualOverride
                )
                repository.saveMetadata(updatedSong, isManual = forcedAlbumArt != null)
                
                _songs.value = _songs.value.map { if (it.id == song.id) updatedSong else it }

                if (_isAutoTagEnabled.value || forcedAlbumArt != null) {
                    performTagWrite(updatedSong)
                }
                
                if (_currentSong.value?.id == song.id) {
                    _currentSong.value = updatedSong
                    _backImageUrl.value = updatedSong.backImageUrl
                }
            }
        } catch (e: Exception) {}
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun clearCache() {
        viewModelScope.launch {
            repository.clearCache()
            loadSongs()
        }
    }

    fun batchFixMetadata() {
        enrichmentJob?.cancel()
        enrichmentJob = viewModelScope.launch {
            _songs.value.filter { song ->
                !song.manualOverride && (song.albumImageUrl == null || song.artistImageUrl == null)
            }.forEach { song ->
                enrichMetadata(song)
                delay(1100)
            }
        }
    }

    private val _searchResults = MutableStateFlow<List<Song>>(emptyList())
    val searchResults: StateFlow<List<Song>> = _searchResults.asStateFlow()

    private val _isSearching = mutableStateOf(false)
    val isSearching: State<Boolean> = _isSearching

    fun searchMetadata(title: String, artist: String) {
        if (!_isOnlineMode.value) return
        viewModelScope.launch {
            _isSearching.value = true
            try {
                val query = "recording:\"$title\" AND artist:\"$artist\""
                val response = musicBrainzService.searchRecording(query)
                val results = response.recordings?.map { res ->
                    val artistMbid = res.artistCredit?.firstOrNull()?.artist?.id
                    val albumMbid = res.releases?.firstOrNull()?.id
                    val albumImageUrl = if (albumMbid != null) "https://coverartarchive.org/release/$albumMbid/front" else null
                    
                    val itunesResponse = try {
                        itunesService.search("${res.artistCredit?.firstOrNull()?.artist?.name} ${res.releases?.firstOrNull()?.title}")
                    } catch (e: Exception) { null }
                    val genre = itunesResponse?.results?.firstOrNull()?.primaryGenreName

                    Song(0, res.title ?: "Unknown", res.artistCredit?.firstOrNull()?.artist?.name ?: "Unknown", res.releases?.firstOrNull()?.title ?: "Unknown", 0, Uri.EMPTY, 0, artistMbid = artistMbid, albumMbid = albumMbid, albumImageUrl = albumImageUrl, genre = genre)
                } ?: emptyList()
                _searchResults.value = results
            } catch (e: Exception) {} finally { _isSearching.value = false }
        }
    }

    fun deleteSong(song: Song) {
        songToDelete = song
        viewModelScope.launch {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val pendingIntent = MediaStore.createDeleteRequest(context.contentResolver, listOf(song.uri))
                    _pendingDeleteRequest.value = pendingIntent
                } else {
                    context.contentResolver.delete(song.uri, null, null)
                    repository.metadataDao.deleteMetadata(song.path)
                    loadSongs()
                }
            } catch (e: Exception) {
                val rse = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    e as? android.app.RecoverableSecurityException
                        ?: e.cause as? android.app.RecoverableSecurityException
                } else null
                
                if (rse != null) {
                    _pendingDeleteRequest.value = rse.userAction.actionIntent
                } else {
                    android.util.Log.e("MusicViewModel", "Failed to delete song", e)
                }
            }
        }
    }

    fun onSongDeleted() {
        songToDelete?.let { song ->
            viewModelScope.launch(Dispatchers.IO) {
                repository.metadataDao.deleteMetadata(song.path)
                withContext(Dispatchers.Main) {
                    loadSongs()
                    songToDelete = null
                }
            }
        }
    }

    private suspend fun performTagWrite(song: Song) {
        try {
            repository.writeTagsToFile(song)
            repository.renameFileToMatchMetadata(song)?.let {
                loadSongs()
            }
        } catch (e: Exception) {
            val isScopedStorageError = e is SecurityException || 
                                     e.cause is SecurityException

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && isScopedStorageError) {
                lastFailedSong = song
                val pendingIntent = MediaStore.createWriteRequest(context.contentResolver, listOf(song.uri))
                _pendingWriteRequest.value = pendingIntent
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val recoverableSecurityException = e as? android.app.RecoverableSecurityException
                    ?: e.cause as? android.app.RecoverableSecurityException
                if (recoverableSecurityException != null) {
                    lastFailedSong = song
                    _pendingWriteRequest.value = recoverableSecurityException.userAction.actionIntent
                }
            }
        }
    }

    fun applyManualMetadata(originalSong: Song, selectedMetadata: Song) {
        viewModelScope.launch {
            var artistImageUrl: String? = null
            if (_isOnlineMode.value) {
                try {
                    val response = audioDbService.searchArtist(selectedMetadata.artist)
                    val artist = response.artists?.firstOrNull { it.name?.lowercase() == selectedMetadata.artist.lowercase() }
                        ?: response.artists?.firstOrNull()
                    artistImageUrl = artist?.thumbUrl ?: artist?.fanartUrl
                } catch (e: Exception) {}
            }

            val updatedSong = originalSong.copy(
                title = selectedMetadata.title,
                artist = selectedMetadata.artist,
                album = selectedMetadata.album,
                artistMbid = selectedMetadata.artistMbid,
                albumMbid = selectedMetadata.albumMbid,
                albumImageUrl = selectedMetadata.albumImageUrl,
                artistImageUrl = artistImageUrl,
                genre = selectedMetadata.genre,
                hasEmbeddedArt = false,
                manualOverride = true
            )
            repository.saveMetadata(updatedSong, isManual = true)
            performTagWrite(updatedSong)
            _songs.value = _songs.value.map { if (it.id == originalSong.id) updatedSong else it }
            
            loadSongs()
            
            if (_currentSong.value?.id == originalSong.id) {
                _currentSong.value = updatedSong
                fetchLyrics(updatedSong)
            }
        }
    }

    fun saveManualMetadata(originalSong: Song, newTitle: String, newArtist: String) {
        viewModelScope.launch {
            val updatedSong = originalSong.copy(
                title = newTitle,
                artist = newArtist,
                manualOverride = true
            )
            repository.saveMetadata(updatedSong, isManual = true)
            performTagWrite(updatedSong)
            _songs.value = _songs.value.map { if (it.id == originalSong.id) updatedSong else it }
            
            loadSongs()
            
            if (_currentSong.value?.id == originalSong.id) {
                _currentSong.value = updatedSong
                fetchLyrics(updatedSong)
            }
        }
    }

    fun saveGenre(song: Song, newGenre: String) {
        viewModelScope.launch {
            val updatedSong = song.copy(
                genre = newGenre,
                manualOverride = true
            )
            repository.saveMetadata(updatedSong, isManual = true)
            performTagWrite(updatedSong)
            _songs.value = _songs.value.map { if (it.id == song.id) updatedSong else it }
            
            loadSongs()
            
            if (_currentSong.value?.id == song.id) {
                _currentSong.value = updatedSong
            }
        }
    }

    fun saveFullMetadata(
        song: Song,
        title: String,
        artist: String,
        album: String,
        albumArtist: String?,
        genre: String?,
        year: Int,
        trackNumber: Int,
        discNumber: Int,
        composer: String?,
        comment: String?
    ) {
        viewModelScope.launch {
            val updatedSong = song.copy(
                title = title,
                artist = artist,
                album = album,
                albumArtist = albumArtist,
                genre = genre,
                year = year,
                trackNumber = trackNumber,
                discNumber = discNumber,
                composer = composer,
                comment = comment,
                manualOverride = true
            )
            repository.saveMetadata(updatedSong, isManual = true)
            performTagWrite(updatedSong)
            _songs.value = _songs.value.map { if (it.id == song.id) updatedSong else it }
            
            loadSongs()
            
            if (_currentSong.value?.id == song.id) {
                _currentSong.value = updatedSong
            }
        }
    }

    fun hideSong(song: Song) {
        viewModelScope.launch {
            repository.toggleHideSong(song)
            loadSongs()
        }
    }

    fun toggleNotPodcast(song: Song) {
        viewModelScope.launch {
            repository.setManualNotPodcast(song, !song.manualNotPodcast)
            loadSongs()
        }
    }

    private fun saveLocalImageToCache(uriStr: String, prefix: String): String {
        if (!uriStr.startsWith("content://")) return uriStr
        return try {
            val uri = Uri.parse(uriStr)
            val file = File(context.cacheDir, "${prefix}_${System.currentTimeMillis()}.jpg")
            context.contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            file.toURI().toString()
        } catch (e: Exception) {
            android.util.Log.e("MusicViewModel", "Failed to copy local image to cache", e)
            uriStr
        }
    }

    fun updateArtistImage(artistName: String, imageUrl: String) {
        viewModelScope.launch {
            val persistentUrl = saveLocalImageToCache(imageUrl, "artist_${artistName.replace(" ", "_")}")
            repository.updateArtistImage(artistName, persistentUrl)
            loadSongs()
        }
    }

    fun updateSongArtwork(song: Song, imageUrl: String) {
        viewModelScope.launch {
            val persistentUrl = saveLocalImageToCache(imageUrl, "song_${song.id}")
            val updatedSong = song.copy(
                albumImageUrl = persistentUrl,
                hasEmbeddedArt = false,
                manualOverride = true
            )
            repository.saveMetadata(updatedSong, isManual = true)
            performTagWrite(updatedSong)
            _songs.value = _songs.value.map { if (it.id == song.id) updatedSong else it }
            
            loadSongs()
            
            if (_currentSong.value?.id == song.id) {
                _currentSong.value = updatedSong
            }
        }
    }

    fun updateAlbumArtwork(album: AlbumInfo, imageUrl: String) {
        viewModelScope.launch {
            val persistentUrl = saveLocalImageToCache(imageUrl, "album_${album.title.replace(" ", "_")}")
            album.songs.forEach { song ->
                val updatedSong = song.copy(
                    albumImageUrl = persistentUrl,
                    hasEmbeddedArt = false,
                    manualOverride = true
                )
                repository.saveMetadata(updatedSong, isManual = true)
                performTagWrite(updatedSong)
            }
            loadSongs()
        }
    }

    private fun updateQueue() {
        controller?.let {
            val items = mutableListOf<Song>()
            for (i in 0 until it.mediaItemCount) {
                val mediaItem = it.getMediaItemAt(i)
                val song = _songs.value.find { s -> s.id.toString() == mediaItem.mediaId }
                if (song != null) {
                    items.add(song)
                }
            }
            _currentQueue.value = items
        }
    }

    fun moveQueueItem(from: Int, to: Int) {
        controller?.moveMediaItem(from, to)
    }

    fun removeFromQueue(index: Int) {
        controller?.removeMediaItem(index)
    }

    fun playSong(song: Song, fromList: List<Song>? = null) {
        _isRadioMode.value = false
        val songList = fromList ?: _songs.value
        if (song.uri == Uri.EMPTY) return
        
        controller?.let { player ->
            if (player.currentMediaItem?.mediaId == song.id.toString() && player.mediaItemCount == songList.size) {
                if (!player.isPlaying) {
                    player.play()
                }
                return
            }

            val mediaItems = songList.map { it.toMediaItem() }
            val startIndex = songList.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
            
            player.stop()
            player.setMediaItems(mediaItems, startIndex, 0L)
            player.prepare()
            player.play()
        }
    }

    fun playSongs(songs: List<Song>, startIndex: Int = 0, shuffle: Boolean = false) {
        if (songs.isEmpty()) return
        
        controller?.let { player ->
            val mediaItems = songs.map { it.toMediaItem() }
            
            val actualStartIndex = if (shuffle) {
                (0 until mediaItems.size).random()
            } else {
                startIndex
            }

            player.stop()
            player.shuffleModeEnabled = shuffle
            player.setMediaItems(mediaItems, actualStartIndex, 0L)
            player.prepare()
            player.play()
        }
    }

    fun playNext(song: Song) {
        controller?.let {
            val index = it.currentMediaItemIndex + 1
            it.addMediaItem(index, song.toMediaItem())
        }
    }

    fun addToQueue(song: Song) {
        controller?.addMediaItem(song.toMediaItem())
    }

    private fun Song.toMediaItem(): MediaItem {
        val albumArtUri = if (this.hasEmbeddedArt) {
            ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), this.albumId)
        } else {
            this.albumImageUrl?.let { Uri.parse(it) }
        }

        val extras = Bundle().apply {
            this@toMediaItem.trackGain?.let { putFloat("track_gain", it) }
            putBoolean("is_video", this@toMediaItem.isVideo)
        }

        val metadata = MediaMetadata.Builder()
            .setTitle(this.title)
            .setArtist(this.artist)
            .setAlbumTitle(this.album)
            .setArtworkUri(albumArtUri)
            .setExtras(extras)
            .build()

        val mediaId = if (this.id == -1L) {
            "yt_audio_${this.uri.toString().hashCode()}"
        } else {
            this.id.toString()
        }

        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(this.uri)
            .setMediaMetadata(metadata)
            .build()
    }

    fun seekTo(positionMs: Long) { controller?.seekTo(positionMs) }
    fun skipNext() { 
        _isVideoMode.value = false
        controller?.seekToNext() 
    }
    fun skipPrevious() { 
        _isVideoMode.value = false
        controller?.seekToPrevious() 
    }
    fun toggleRepeatMode() {
        controller?.repeatMode = when (_repeatMode.intValue) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }
    fun toggleShuffleMode() { controller?.shuffleModeEnabled = !_shuffleMode.value }
    fun togglePlayPause() {
        if (controller?.isPlaying == true) {
            viewModelScope.launch {
                sendEqCommand("FADE_OUT", Bundle().apply { putInt("duration", 250) })
                delay(250)
                controller?.pause()
            }
        } else {
            controller?.play()
            sendEqCommand("FADE_IN", Bundle().apply { putInt("duration", 400) })
        }
    }
    fun stop() { 
        controller?.stop() 
        _isVideoMode.value = false
    }

    fun identifySong(song: Song) {
        if (!_isOnlineMode.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _isSearching.value = true
            val originalFile = File(song.path)
            val tempFile = File(context.cacheDir, "fp_${System.currentTimeMillis()}.${originalFile.extension.ifEmpty { "mp3" }}")
            try {
                if (song.path.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(context, "Audio file path is empty", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }

                context.contentResolver.openInputStream(song.uri)?.use { input ->
                    tempFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }

                if (!tempFile.exists() || tempFile.length() == 0L) {
                    throw Exception("Failed to prepare file for fingerprinting")
                }
                
                val result = fingerprintSemaphore.withPermit {
                    FpCalc.get(context).makeFingerprint(arrayOf("-length", "120", tempFile.absolutePath))
                }
                
                var fingerprint: String? = null
                var duration: Int? = null
                
                result.split("\n").forEach { line ->
                    if (line.startsWith("FINGERPRINT=")) {
                        fingerprint = line.substringAfter("FINGERPRINT=")
                    } else if (line.startsWith("DURATION=")) {
                        duration = line.substringAfter("DURATION=").toIntOrNull()
                    }
                }

                android.util.Log.d("MusicViewModel", "Fingerprint length: ${fingerprint?.length ?: 0}, Duration: $duration")

                if (fingerprint != null && duration != null) {
                    android.util.Log.d("MusicViewModel", "Sending AcoustID lookup...")
                    val acoustIdKey = com.steel101.musicplayer.BuildConfig.ACOUSTID_KEY_DATA
                        .split(",")
                        .map { it.toInt().toChar() }
                        .joinToString("")

                    val response = acoustIdService.lookup(
                        client = acoustIdKey,
                        duration = duration!!,
                        fingerprint = fingerprint!!
                    )
                    
                    android.util.Log.d("MusicViewModel", "AcoustID Response Status: ${response.status}")

                    if (response.status != "ok") {
                        withContext(Dispatchers.Main) {
                            android.widget.Toast.makeText(context, "AcoustID API Error: ${response.status}", android.widget.Toast.LENGTH_SHORT).show()
                        }
                        return@launch
                    }

                    val bestResult = response.results?.maxByOrNull { it.score }
                    val bestRecording = bestResult?.recordings?.firstOrNull()

                    if (bestRecording != null) {
                        val mbid = bestRecording.mbids?.firstOrNull() ?: bestRecording.id
                        android.util.Log.d("MusicViewModel", "AcoustID found recording, MBID: $mbid, searching MusicBrainz...")
                        val mbResponse = musicBrainzService.searchRecording("rid:$mbid")
                        val mbMatch = mbResponse.recordings?.firstOrNull()

                        var albumImageUrl: String? = song.albumImageUrl
                        var genre: String? = song.genre
                        
                        val itunesResponse = try {
                            itunesService.search("${mbMatch?.artistCredit?.firstOrNull()?.artist?.name ?: bestRecording.artists?.firstOrNull()?.name} ${mbMatch?.releases?.firstOrNull()?.title ?: song.album}")
                        } catch (e: Exception) { null }
                        
                        val itunesResult = itunesResponse?.results?.firstOrNull()
                        
                        if (albumImageUrl == null) {
                            val releaseMbid = mbMatch?.releases?.firstOrNull()?.id
                            albumImageUrl = if (releaseMbid != null) "https://coverartarchive.org/release/$releaseMbid/front-500" else null
                        }
                        
                        if (albumImageUrl == null) {
                            albumImageUrl = itunesResult?.artworkUrl100?.replace("100x100", "600x600")
                        }
                        
                        if (genre == null || genre == "Unknown") {
                            genre = itunesResult?.primaryGenreName
                        }

                        val identified = song.copy(
                            title = mbMatch?.title ?: bestRecording.title ?: song.title,
                            artist = mbMatch?.artistCredit?.firstOrNull()?.artist?.name 
                                     ?: bestRecording.artists?.firstOrNull()?.name ?: song.artist,
                            album = mbMatch?.releases?.firstOrNull()?.title ?: song.album,
                            year = mbMatch?.releases?.firstOrNull()?.date?.take(4)?.toIntOrNull() ?: song.year,
                            artistMbid = mbMatch?.artistCredit?.firstOrNull()?.artist?.id 
                                         ?: bestRecording.artists?.firstOrNull()?.id,
                            albumMbid = mbMatch?.releases?.firstOrNull()?.id,
                            albumImageUrl = albumImageUrl,
                            genre = genre,
                            manualOverride = true
                        )
                        
                        repository.saveMetadata(identified, isManual = true)
                        performTagWrite(identified)
                        
                        withContext(Dispatchers.Main) {
                            loadSongs()
                            android.widget.Toast.makeText(context, "AcoustID Matched: ${identified.title}", android.widget.Toast.LENGTH_LONG).show()
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            android.widget.Toast.makeText(context, "Fingerprint not found in database", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(context, "Could not generate audio fingerprint", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicViewModel", "Identify failed", e)
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(context, "Error during fingerprinting", android.widget.Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (tempFile.exists()) tempFile.delete()
                _isSearching.value = false
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        positionUpdateJob?.cancel()
        visualizer?.release()
        controller?.release()
        MediaController.releaseFuture(controllerFuture)
    }
}
