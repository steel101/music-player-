package com.steel101.musicplayer.network

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

object DownloadStatus {
    private val _downloadingTracks = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadingTracks: StateFlow<Map<String, Float>> = _downloadingTracks.asStateFlow()
    
    private val _onDownloadFinished = MutableStateFlow<String?>(null)
    val onDownloadFinished: StateFlow<String?> = _onDownloadFinished.asStateFlow()

    fun updateProgress(trackKey: String, progress: Float) {
        _downloadingTracks.value = _downloadingTracks.value + (trackKey to progress)
    }
    
    fun removeTrack(trackKey: String) {
        _downloadingTracks.value = _downloadingTracks.value - trackKey
    }

    fun notifyFinished(trackKey: String) {
        _onDownloadFinished.value = trackKey
        _onDownloadFinished.value = null
    }
}

class DownloadService : Service() {
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    private val CHANNEL_ID = "downloads"
    private val NOTIFICATION_ID_BASE = 1000
    private val activeJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val activeCalls = java.util.concurrent.ConcurrentHashMap<String, okhttp3.Call>()
    private val ACTION_CANCEL = "com.steel101.musicplayer.CANCEL_DOWNLOAD"

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            val trackKey = intent.getStringExtra("trackKey")
            trackKey?.let { cancelDownload(it) }
            return START_NOT_STICKY
        }

        val trackTitle = intent?.getStringExtra("trackTitle") ?: return START_NOT_STICKY
        val artistName = intent.getStringExtra("artistName") ?: return START_NOT_STICKY
        val isVideo = intent.getBooleanExtra("isVideo", false)
        val trackKey = "$artistName - $trackTitle"

        if (DownloadStatus.downloadingTracks.value.containsKey(trackKey)) return START_NOT_STICKY

        val initialNotification = createInitialNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID_BASE, initialNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID_BASE, initialNotification)
        }

        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            startDownload(trackTitle, artistName, trackKey, isVideo)
        }
        activeJobs[trackKey] = job
        job.start()

        return START_NOT_STICKY
    }

    private fun cancelDownload(trackKey: String) {
        activeCalls[trackKey]?.cancel()
        activeCalls.remove(trackKey)
        activeJobs[trackKey]?.cancel()
        activeJobs.remove(trackKey)
        DownloadStatus.removeTrack(trackKey)
        if (activeJobs.isEmpty()) {
            stopForeground(true)
            stopSelf()
        }
    }

    private fun createInitialNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Preparing download...")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    private suspend fun startDownload(trackTitle: String, artistName: String, trackKey: String, isVideo: Boolean, attempt: Int = 1) {
        DownloadStatus.updateProgress(trackKey, 0f)
        showNotification(trackTitle, trackKey, true, 0)

        val safeTrackKey = trackKey.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        var outputFile: File? = null
        var fileWritten = false
        val tempFiles = mutableListOf<File>()

        try {
            val youtube = ServiceList.YouTube
            var searchExtractor = youtube.getSearchExtractor(trackKey)
            searchExtractor.fetchPage()
            
            var videoItem = searchExtractor.initialPage.items.filterIsInstance<StreamInfoItem>().firstOrNull()
            if (videoItem == null) {
                searchExtractor = youtube.getSearchExtractor(trackTitle)
                searchExtractor.fetchPage()
                videoItem = searchExtractor.initialPage.items.filterIsInstance<StreamInfoItem>().firstOrNull()
            }

            if (videoItem != null && videoItem.url != null) {
                
                currentCoroutineContext().ensureActive()
                val streamExtractor = youtube.getStreamExtractor(videoItem.url)
                streamExtractor.fetchPage()

                val thumbnails = streamExtractor.thumbnails
                val thumbnailUrl = if (thumbnails != null && thumbnails.isNotEmpty()) {
                    thumbnails.last().url
                } else {
                    videoItem.thumbnails?.lastOrNull()?.url
                }
                
                if (isVideo) {
                    val moviesFolder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "music player")
                    if (!moviesFolder.exists()) moviesFolder.mkdirs()
                    val finalFile = File(moviesFolder, "$safeTrackKey.mp4")
                    outputFile = finalFile

                    val muxedStream = streamExtractor.videoStreams
                        .filter { it.format?.suffix?.contains("mp4") == true }
                        .maxByOrNull { it.bitrate }
                        ?: streamExtractor.videoStreams.maxByOrNull { it.bitrate }

                    var muxedDone = false
                    if (muxedStream?.url != null) {
                        try {
                            downloadUrlToFile(muxedStream.url!!, finalFile, trackKey, trackTitle, 0f, 1f)
                            muxedDone = true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            android.util.Log.w("DownloadService", "Combined video stream failed, trying separate video and audio", e)
                            finalFile.delete()
                        }
                    }

                    if (!muxedDone) {
                        // YouTube often sends no combined video+audio stream now. Download the
                        // video-only and audio-only streams and merge them into one MP4.
                        val mp4VideoStreams = streamExtractor.videoOnlyStreams.filter {
                            it.url != null && it.format?.suffix?.contains("mp4") == true
                        }
                        val avcVideoStreams = mp4VideoStreams.filter {
                            it.codec?.contains("avc", ignoreCase = true) == true
                        }
                        val videoCandidates = avcVideoStreams.ifEmpty { mp4VideoStreams }
                        val cappedVideoCandidates = videoCandidates.filter { it.height in 1..720 }
                        val videoStream = (cappedVideoCandidates.ifEmpty { videoCandidates }).maxByOrNull { it.bitrate }
                        val audioStream = streamExtractor.audioStreams
                            .filter { it.url != null && it.format?.suffix?.contains("m4a") == true }
                            .maxByOrNull { it.bitrate }

                        if (videoStream?.url == null) throw Exception("No video stream")
                        if (audioStream?.url == null) throw Exception("No audio stream")

                        val videoTemp = File(cacheDir, "yt_video_${trackKey.hashCode()}.mp4")
                        val audioTemp = File(cacheDir, "yt_audio_${trackKey.hashCode()}.m4a")
                        tempFiles.add(videoTemp)
                        tempFiles.add(audioTemp)

                        downloadUrlToFile(videoStream.url!!, videoTemp, trackKey, trackTitle, 0f, 0.85f)
                        downloadUrlToFile(audioStream.url!!, audioTemp, trackKey, trackTitle, 0.85f, 0.97f)

                        DownloadStatus.updateProgress(trackKey, 0.98f)
                        showNotification(trackTitle, trackKey, true, 98)
                        muxVideoAndAudio(videoTemp, audioTemp, finalFile)
                    }
                    fileWritten = true
                } else {
                    val mediaStream = streamExtractor.audioStreams
                        .filter { it.format?.suffix?.contains("m4a") == true }
                        .maxByOrNull { it.bitrate }
                        ?: streamExtractor.audioStreams.maxByOrNull { it.bitrate }

                    val streamUrl = mediaStream?.url
                    if (streamUrl != null) {
                        val baseFolder = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
                        if (!baseFolder.exists()) baseFolder.mkdirs()
                        val extension = mediaStream.format?.suffix ?: "m4a"
                        val finalFile = File(baseFolder, "$safeTrackKey.$extension")
                        outputFile = finalFile

                        val request = Request.Builder()
                            .url(streamUrl)
                            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                            .build()

                        val call = client.newCall(request)
                        activeCalls[trackKey] = call
                        
                        call.execute().use { response ->
                            if (!response.isSuccessful) throw Exception("Failed: ${response.code}")
                            
                            val body = response.body ?: throw Exception("Empty body")
                            val contentLength = body.contentLength()
                            
                            body.byteStream().use { input ->
                                FileOutputStream(finalFile).use { output ->
                                    val data = ByteArray(8192)
                                    var totalRead = 0L
                                    var bytesRead: Int
                                    var lastReported = -1
                                    
                                    while (input.read(data).also { bytesRead = it } != -1) {
                                        currentCoroutineContext().ensureActive()
                                        output.write(data, 0, bytesRead)
                                        totalRead += bytesRead
                                        if (contentLength > 0) {
                                            val progress = totalRead.toFloat() / contentLength
                                            DownloadStatus.updateProgress(trackKey, progress)
                                            
                                            val current = (progress * 100).toInt()
                                            if (current > lastReported) {
                                                lastReported = current
                                                showNotification(trackTitle, trackKey, true, current)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        activeCalls.remove(trackKey)
                        fileWritten = true
                    } else throw Exception("No audio stream")
                }

                val savedFile = outputFile ?: throw Exception("No output file")
                thumbnailUrl?.let { url ->
                    downloadThumbnail(url, trackKey)
                }

                MediaScannerConnection.scanFile(this@DownloadService, arrayOf(savedFile.absolutePath), null) { _, _ ->
                    DownloadStatus.notifyFinished(trackKey)
                }
                
                showNotification(trackTitle, trackKey, false, 100, true)
            } else throw Exception("No video found")
        } catch (e: Exception) {
            val isCancelled = e is CancellationException || 
                             (e is java.io.IOException && e.message?.contains("Canceled", ignoreCase = true) == true)
            
            if (isCancelled) {
                outputFile?.delete()
                android.util.Log.d("DownloadService", "Download cancelled and file deleted: $trackKey")
            } else {
                if (!fileWritten) outputFile?.delete()
                if (attempt < 3) {
                    android.util.Log.w("DownloadService", "Download attempt $attempt failed, retrying: $trackKey", e)
                    activeCalls.remove(trackKey)
                    delay(1500)
                    return startDownload(trackTitle, artistName, trackKey, isVideo, attempt + 1)
                }
                android.util.Log.e("DownloadService", "Download failed: $trackKey", e)
                showNotification(trackTitle, trackKey, false, 0, false)
            }
        } finally {
            tempFiles.forEach { it.delete() }
            activeCalls.remove(trackKey)
            activeJobs.remove(trackKey)
            DownloadStatus.removeTrack(trackKey)
            if (activeJobs.isEmpty()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    stopForeground(true)
                }
                stopSelf()
            }
        }
    }

    private suspend fun downloadUrlToFile(
        url: String,
        destFile: File,
        trackKey: String,
        trackTitle: String,
        progressStart: Float,
        progressEnd: Float
    ) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
            .build()

        val call = client.newCall(request)
        activeCalls[trackKey] = call

        call.execute().use { response ->
            if (!response.isSuccessful) throw Exception("Failed: ${response.code}")

            val body = response.body ?: throw Exception("Empty body")
            val contentLength = body.contentLength()
            var totalRead = 0L
            var lastReported = -1

            body.byteStream().use { input ->
                FileOutputStream(destFile).use { output ->
                    val data = ByteArray(8192)
                    var bytesRead: Int
                    while (input.read(data).also { bytesRead = it } != -1) {
                        currentCoroutineContext().ensureActive()
                        output.write(data, 0, bytesRead)
                        totalRead += bytesRead
                        if (contentLength > 0) {
                            val progress = progressStart + (progressEnd - progressStart) * (totalRead.toFloat() / contentLength)
                            DownloadStatus.updateProgress(trackKey, progress)
                            val current = (progress * 100).toInt()
                            if (current > lastReported) {
                                lastReported = current
                                showNotification(trackTitle, trackKey, true, current)
                            }
                        }
                    }
                }
            }
        }
        activeCalls.remove(trackKey)
    }

    private fun findTrack(extractor: android.media.MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME)
            if (mime?.startsWith(mimePrefix) == true) return i
        }
        return -1
    }

    private suspend fun muxVideoAndAudio(videoFile: File, audioFile: File, outputFile: File) {
        val videoExtractor = android.media.MediaExtractor()
        val audioExtractor = android.media.MediaExtractor()
        var muxer: android.media.MediaMuxer? = null
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            val videoTrack = findTrack(videoExtractor, "video/")
            if (videoTrack < 0) throw Exception("No video track in downloaded video")
            videoExtractor.selectTrack(videoTrack)
            val videoFormat = videoExtractor.getTrackFormat(videoTrack)

            audioExtractor.setDataSource(audioFile.absolutePath)
            val audioTrack = findTrack(audioExtractor, "audio/")
            if (audioTrack < 0) throw Exception("No audio track in downloaded audio")
            audioExtractor.selectTrack(audioTrack)
            val audioFormat = audioExtractor.getTrackFormat(audioTrack)

            val m = android.media.MediaMuxer(outputFile.absolutePath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            if (videoFormat.containsKey(android.media.MediaFormat.KEY_ROTATION)) {
                m.setOrientationHint(videoFormat.getInteger(android.media.MediaFormat.KEY_ROTATION))
            }
            val muxerVideoTrack = m.addTrack(videoFormat)
            val muxerAudioTrack = m.addTrack(audioFormat)
            m.start()

            var bufferSize = 1024 * 1024
            if (videoFormat.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)) {
                bufferSize = maxOf(bufferSize, videoFormat.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE))
            }
            if (audioFormat.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)) {
                bufferSize = maxOf(bufferSize, audioFormat.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE))
            }
            val videoBuffer = ByteBuffer.allocate(bufferSize)
            val audioBuffer = ByteBuffer.allocate(bufferSize)
            val videoInfo = android.media.MediaCodec.BufferInfo()
            val audioInfo = android.media.MediaCodec.BufferInfo()

            var hasVideo = false
            var hasAudio = false
            var videoDone = false
            var audioDone = false
            while (!videoDone || !audioDone) {
                currentCoroutineContext().ensureActive()
                if (!hasVideo && !videoDone) {
                    val size = videoExtractor.readSampleData(videoBuffer, 0)
                    if (size < 0) {
                        videoDone = true
                    } else {
                        videoInfo.offset = 0
                        videoInfo.size = size
                        videoInfo.presentationTimeUs = videoExtractor.sampleTime
                        videoInfo.flags = videoExtractor.sampleFlags
                        hasVideo = true
                    }
                }
                if (!hasAudio && !audioDone) {
                    val size = audioExtractor.readSampleData(audioBuffer, 0)
                    if (size < 0) {
                        audioDone = true
                    } else {
                        audioInfo.offset = 0
                        audioInfo.size = size
                        audioInfo.presentationTimeUs = audioExtractor.sampleTime
                        audioInfo.flags = audioExtractor.sampleFlags
                        hasAudio = true
                    }
                }
                if (hasVideo && (!hasAudio || videoInfo.presentationTimeUs <= audioInfo.presentationTimeUs)) {
                    m.writeSampleData(muxerVideoTrack, videoBuffer, videoInfo)
                    hasVideo = false
                    videoExtractor.advance()
                } else if (hasAudio) {
                    m.writeSampleData(muxerAudioTrack, audioBuffer, audioInfo)
                    hasAudio = false
                    audioExtractor.advance()
                }
            }
            m.stop()
        } finally {
            try { videoExtractor.release() } catch (_: Exception) {}
            try { audioExtractor.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    private fun downloadThumbnail(url: String, trackKey: String) {
        try {
            val safeTrackKey = trackKey.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            android.util.Log.d("DownloadService", "Downloading thumbnail: $url for $safeTrackKey")
            val request = Request.Builder().url(url).build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body
                    if (body != null) {
                        val cacheDir = File(cacheDir, "artwork")
                        if (!cacheDir.exists()) cacheDir.mkdirs()
                        val file = File(cacheDir, "$safeTrackKey.jpg")
                        
                        body.byteStream().use { input ->
                            FileOutputStream(file).use { output ->
                                input.copyTo(output)
                            }
                        }
                        android.util.Log.d("DownloadService", "Thumbnail saved to: ${file.absolutePath} (Size: ${file.length()})")
                    }
                } else {
                    android.util.Log.e("DownloadService", "Thumbnail download failed: ${response.code}")
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("DownloadService", "Error saving thumbnail", e)
        }
    }

    private fun showNotification(title: String, trackKey: String, isOngoing: Boolean, progress: Int, success: Boolean = true) {
        val ongoingDownloads = DownloadStatus.downloadingTracks.value
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        
        if (isOngoing) {
            val cancelIntent = Intent(this, DownloadService::class.java).apply {
                action = ACTION_CANCEL
                putExtra("trackKey", trackKey)
            }
            val cancelPendingIntent = PendingIntent.getService(
                this, 
                trackKey.hashCode(), 
                cancelIntent, 
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_UPDATE_CURRENT
            )

            val builder = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPendingIntent)

            if (ongoingDownloads.size > 1) {
                builder.setContentTitle("Downloading ${ongoingDownloads.size} tracks")
                val totalProgress = ongoingDownloads.values.sum() / ongoingDownloads.size
                builder.setProgress(100, (totalProgress * 100).toInt(), false)
                builder.setContentText("Total progress: ${(totalProgress * 100).toInt()}%")
            } else if (ongoingDownloads.isNotEmpty()) {
                val currentTitle = ongoingDownloads.keys.first().substringAfter(" - ")
                val currentProgress = (ongoingDownloads.values.first() * 100).toInt()
                builder.setContentTitle("Downloading $currentTitle")
                builder.setContentText("$currentProgress%")
                builder.setProgress(100, currentProgress, false)
            } else {
                builder.setContentTitle("Downloading...")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID_BASE, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID_BASE, builder.build())
            }
        } else {
            val builder = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(if (success) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                .setContentTitle(if (success) "Download Complete" else "Download Failed")
                .setContentText(if (success) "Finished downloading $title" else "Failed to download $title")
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setAutoCancel(true)

            manager.notify(trackKey.hashCode(), builder.build())
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW)
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        serviceJob.cancel()
        super.onDestroy()
    }
}
