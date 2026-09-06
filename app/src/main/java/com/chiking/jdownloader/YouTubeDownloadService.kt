package com.chiking.jdownloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

/**
 * Downloads a YouTube video and audio stream and merges them into one MP4.
 *
 * This exists because YouTube can't go through [android.app.DownloadManager]
 * like the other three sites do, for two reasons:
 *
 *  1. There is no single URL to hand it — video and audio arrive separately and
 *     have to be muxed back together locally.
 *  2. googlevideo answers a plain GET with 403 and ignores `Range:` headers on
 *     these URLs. The byte range has to travel as a query parameter instead, so
 *     the transfer is driven a megabyte at a time from here.
 *
 * Jobs run one at a time; the service stays in the foreground with a progress
 * notification for as long as any are outstanding.
 */
class YouTubeDownloadService : Service() {

    companion object {
        private const val CHANNEL_ID = "jdownloader_youtube"
        private const val PROGRESS_NOTIFICATION_ID = 1000
        private const val CHUNK_BYTES = 1L shl 20
        private const val MAX_CHUNK_ATTEMPTS = 4

        private const val EXTRA_TITLE = "title"
        private const val EXTRA_QUALITY = "quality"
        private const val EXTRA_VIDEO_URL = "videoUrl"
        private const val EXTRA_VIDEO_BYTES = "videoBytes"
        private const val EXTRA_AUDIO_URL = "audioUrl"
        private const val EXTRA_AUDIO_BYTES = "audioBytes"
        private const val ACTION_CANCEL = "com.chiking.jdownloader.CANCEL_YOUTUBE"

        fun start(context: Context, streams: YouTube.Streams) {
            val intent = Intent(context, YouTubeDownloadService::class.java)
                .putExtra(EXTRA_TITLE, streams.title)
                .putExtra(EXTRA_QUALITY, streams.qualityLabel)
                .putExtra(EXTRA_VIDEO_URL, streams.videoUrl)
                .putExtra(EXTRA_VIDEO_BYTES, streams.videoBytes)
                .putExtra(EXTRA_AUDIO_URL, streams.audioUrl)
                .putExtra(EXTRA_AUDIO_BYTES, streams.audioBytes)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    // limitedParallelism(1) serialises the jobs: two 1080p downloads at once
    // would just split the same bandwidth and double the cache footprint.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val outstanding = AtomicInteger(0)
    private var completed = 0

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "YouTube download progress" }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            scope.coroutineContext.cancelChildren()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent == null) return START_NOT_STICKY

        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val quality = intent.getStringExtra(EXTRA_QUALITY).orEmpty()
        val videoUrl = intent.getStringExtra(EXTRA_VIDEO_URL) ?: return START_NOT_STICKY
        val audioUrl = intent.getStringExtra(EXTRA_AUDIO_URL) ?: return START_NOT_STICKY
        val videoBytes = intent.getLongExtra(EXTRA_VIDEO_BYTES, 0L)
        val audioBytes = intent.getLongExtra(EXTRA_AUDIO_BYTES, 0L)

        // Android gives a foreground service only a few seconds to post its
        // notification, so this happens before any work is queued.
        goForeground(progressNotification(title, quality, 0))
        outstanding.incrementAndGet()

        scope.launch {
            try {
                runJob(title, quality, videoUrl, videoBytes, audioUrl, audioBytes)
            } catch (e: CancellationException) {
                throw e // Cancelled from the notification — nothing to report.
            } catch (e: Exception) {
                notifyDone(title, "Download failed: ${e.message ?: "unknown error"}", failed = true)
            } finally {
                if (outstanding.decrementAndGet() == 0) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun runJob(
        title: String,
        quality: String,
        videoUrl: String,
        videoBytes: Long,
        audioUrl: String,
        audioBytes: Long
    ) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val videoFile = File(cacheDir, "yt_video_$stamp.mp4")
        val audioFile = File(cacheDir, "yt_audio_$stamp.m4a")
        val total = (videoBytes + audioBytes).coerceAtLeast(1L)

        try {
            var done = 0L
            downloadStream(videoUrl, videoFile, videoBytes) { fetched ->
                done = fetched
                // The merge still has to run afterwards, so the bar tops out at 95%.
                updateProgress(title, quality, ((done * 95) / total).toInt())
            }
            val afterVideo = videoFile.length()
            downloadStream(audioUrl, audioFile, audioBytes) { fetched ->
                done = afterVideo + fetched
                updateProgress(title, quality, ((done * 95) / total).toInt())
            }

            coroutineContext.ensureActive()
            updateProgress(title, quality, 97, "Merging video and audio…")

            val fileName = "Jdownloader_YouTube_$stamp.mp4"
            val where = writeMerged(videoFile, audioFile, fileName)
            notifyDone(title, "Saved to $where")
        } finally {
            videoFile.delete()
            audioFile.delete()
        }
    }

    /**
     * Pulls one stream down in [CHUNK_BYTES] slices. [expected] is the length
     * YouTube advertised; when it is absent (0) the loop runs until a slice
     * comes back short.
     */
    private suspend fun downloadStream(
        url: String,
        dest: File,
        expected: Long,
        onProgress: (Long) -> Unit
    ) {
        var pos = 0L
        FileOutputStream(dest).use { out ->
            while (expected <= 0L || pos < expected) {
                coroutineContext.ensureActive()
                val end = if (expected > 0L) minOf(pos + CHUNK_BYTES, expected) - 1 else pos + CHUNK_BYTES - 1
                val written = fetchChunk(url, pos, end, out)
                if (written <= 0L) break
                pos += written
                onProgress(pos)
                if (expected <= 0L && written < CHUNK_BYTES) break
            }
        }
        if (expected > 0L && pos < expected) {
            throw IOException("stream ended early at $pos of $expected bytes")
        }
    }

    private suspend fun fetchChunk(url: String, start: Long, end: Long, out: FileOutputStream): Long {
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            try {
                val request = Request.Builder()
                    .url("$url&range=$start-$end")
                    .header("User-Agent", YouTube.CLIENT_UA)
                    .build()
                // The chunk is buffered whole before anything reaches the file: a
                // transfer that dies halfway would otherwise leave those bytes on
                // disk and the retry would append the same range a second time.
                val bytes = client.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} at byte $start")
                    val body = resp.body ?: throw IOException("empty chunk at byte $start")
                    body.bytes()
                }
                out.write(bytes)
                return bytes.size.toLong()
            } catch (e: IOException) {
                attempt++
                if (attempt >= MAX_CHUNK_ATTEMPTS) throw e
                delay(300L * (1L shl (attempt - 1)))
            }
        }
    }

    /** Muxes the two streams into Downloads and returns where it landed. */
    private fun writeMerged(video: File, audio: File, fileName: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("couldn't create the file in Downloads")
            try {
                contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                    mux(video, audio, pfd.fileDescriptor)
                } ?: throw IOException("couldn't open the output file")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null)
                throw e
            }
            return "Downloads/$fileName"
        }

        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        val target = File(dir, fileName)
        FileOutputStream(target).use { mux(video, audio, it.fd) }
        MediaScannerConnection.scanFile(this, arrayOf(target.absolutePath), arrayOf("video/mp4"), null)
        return "Downloads/$fileName"
    }

    /**
     * Straight remux — the streams are already H.264 and AAC, so the samples are
     * copied into one MP4 container without re-encoding.
     */
    private fun mux(video: File, audio: File, target: FileDescriptor) {
        val videoExtractor = MediaExtractor().apply { setDataSource(video.absolutePath) }
        val audioExtractor = MediaExtractor().apply { setDataSource(audio.absolutePath) }
        val muxer = MediaMuxer(target, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val videoTrack = selectTrack(videoExtractor, "video/")
            val audioTrack = selectTrack(audioExtractor, "audio/")
            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            val audioFormat = audioExtractor.getTrackFormat(audioTrack)

            val videoOut = muxer.addTrack(videoFormat)
            val audioOut = muxer.addTrack(audioFormat)
            muxer.start()
            copySamples(videoExtractor, muxer, videoOut, bufferSize(videoFormat))
            copySamples(audioExtractor, muxer, audioOut, bufferSize(audioFormat))
            muxer.stop()
        } finally {
            muxer.release()
            videoExtractor.release()
            audioExtractor.release()
        }
    }

    private fun selectTrack(extractor: MediaExtractor, prefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(prefix)) {
                extractor.selectTrack(i)
                return i
            }
        }
        throw IOException("no $prefix track in the downloaded stream")
    }

    private fun bufferSize(format: MediaFormat): Int =
        if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(256 * 1024)
        } else {
            2 * 1024 * 1024
        }

    private fun copySamples(extractor: MediaExtractor, muxer: MediaMuxer, track: Int, bufferSize: Int) {
        val buffer = ByteBuffer.allocate(bufferSize)
        val info = MediaCodec.BufferInfo()
        while (true) {
            val read = extractor.readSampleData(buffer, 0)
            if (read < 0) break
            info.offset = 0
            info.size = read
            info.presentationTimeUs = extractor.sampleTime
            info.flags = extractor.sampleFlags
            muxer.writeSampleData(track, buffer, info)
            extractor.advance()
        }
    }

    private fun goForeground(notification: Notification) {
        ServiceCompat.startForeground(
            this,
            PROGRESS_NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }
        )
    }

    private var lastShownPercent = -1

    private fun updateProgress(title: String, quality: String, percent: Int, note: String? = null) {
        // Re-posting on every megabyte makes the shade flicker and costs more
        // than the download does, so only whole-percent changes get through.
        if (note == null && percent == lastShownPercent) return
        lastShownPercent = percent
        notifications.notify(PROGRESS_NOTIFICATION_ID, progressNotification(title, quality, percent, note))
    }

    private fun progressNotification(
        title: String,
        quality: String,
        percent: Int,
        note: String? = null
    ): Notification {
        val cancel = PendingIntent.getService(
            this,
            0,
            Intent(this, YouTubeDownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title.ifBlank { "YouTube video" })
            .setContentText(note ?: "Downloading $quality — $percent%")
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancel)
            .build()
    }

    private fun notifyDone(title: String, message: String, failed: Boolean = false) {
        completed++
        notifications.notify(
            PROGRESS_NOTIFICATION_ID + completed,
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(
                    if (failed) android.R.drawable.stat_notify_error
                    else android.R.drawable.stat_sys_download_done
                )
                .setContentTitle(title.ifBlank { "YouTube video" })
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .build()
        )
    }
}
