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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/** What the UI shows: the chomper and the status line both read this. */
sealed class DownloadState {
    object Idle : DownloadState()
    /** [percent] is 0..100, or -1 while the amount is unknown (starting, merging). */
    data class Active(val title: String, val site: Site, val percent: Int, val note: String) : DownloadState()
    data class Done(val title: String, val where: String) : DownloadState()
    data class Failed(val title: String, val message: String) : DownloadState()
}

/**
 * Downloads every video the app saves, for every site, and keeps going with a
 * progress notification while the app is in the background.
 *
 * Speed: each file is fetched as [CHUNK_BYTES] pieces by [WORKERS] parallel
 * requests over the shared HTTP client, written straight into place in the
 * file. Sites that throttle a single connection (YouTube especially) go several
 * times faster this way than the old one-megabyte-at-a-time loop. Servers that
 * don't support ranged requests get one plain streamed download instead.
 *
 * Jobs run one at a time; a second link shared mid-download waits its turn.
 */
class DownloadService : Service() {

    companion object {
        private const val CHANNEL_ID = "pakman_downloads"
        private const val PROGRESS_NOTIFICATION_ID = 1000
        private const val CHUNK_BYTES = 2L shl 20
        private const val WORKERS = 4
        private const val MAX_ATTEMPTS = 4
        private const val EXTRA_JOB = "job"
        private const val ACTION_CANCEL = "com.chiking.pakman.CANCEL"

        private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
        val state: StateFlow<DownloadState> get() = _state

        // Media objects hold maps and nested streams, so they stay in memory and
        // only an ID travels through the Intent. The foreground service keeps the
        // process alive for as long as jobs are pending.
        private val pending = ConcurrentHashMap<Int, Media>()
        private val nextJob = AtomicInteger(1)

        fun start(context: Context, media: Media) {
            val id = nextJob.getAndIncrement()
            pending[id] = media
            _state.value = DownloadState.Active(media.title, media.site, -1, "Starting…")
            ContextCompat.startForegroundService(
                context,
                Intent(context, DownloadService::class.java).putExtra(EXTRA_JOB, id)
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val oneAtATime = Mutex()
    private val outstanding = AtomicInteger(0)
    private var completed = 0
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Download progress" }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            scope.coroutineContext.cancelChildren()
            pending.clear()
            _state.value = DownloadState.Failed("", "Download cancelled")
            stopSelf()
            return START_NOT_STICKY
        }
        val media = intent?.getIntExtra(EXTRA_JOB, 0)?.let { pending.remove(it) }

        // Android allows a foreground service only a few seconds to post its
        // notification, so that happens before anything else.
        goForeground(progressNotification(media?.title.orEmpty(), -1, "Starting…"))
        if (media == null) {
            if (outstanding.get() == 0) stopSelf()
            return START_NOT_STICKY
        }
        outstanding.incrementAndGet()

        scope.launch {
            try {
                oneAtATime.withLock { runJob(media) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = "Download failed: ${e.message ?: "unknown error"}"
                _state.value = DownloadState.Failed(media.title, msg)
                notifyDone(media.title, msg, failed = true)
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

    private suspend fun runJob(media: Media) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val videoFile = File(cacheDir, "dl_video_$stamp.part")
        val audioFile = File(cacheDir, "dl_audio_$stamp.part")
        val fileName = "PakMan_${media.site.label}_$stamp.mp4"
        val label = listOf(media.site.label, media.quality).filter { it.isNotBlank() }.joinToString(" ")

        try {
            report(media, -1, "Sizing up $label…")
            val videoSize = sizeOf(media.video)
            val audioSize = media.audio?.let { sizeOf(it) }
            // Progress is only a percentage when every track's size is known.
            val total = if (videoSize.total > 0 && (audioSize == null || audioSize.total > 0)) {
                videoSize.total + (audioSize?.total ?: 0L)
            } else 0L
            val done = AtomicLong(0)
            val cap = if (media.audio != null) 95 else 99 // leave room for the merge / save step

            val ticker = scope.launch {
                while (true) {
                    val pct = if (total > 0) ((done.get() * cap) / total).toInt() else -1
                    report(media, pct, if (pct >= 0) "Chomping $label — $pct%" else "Chomping $label…")
                    delay(250)
                }
            }
            try {
                fetch(media.video, videoSize, videoFile) { done.addAndGet(it) }
                if (media.audio != null && audioSize != null) {
                    fetch(media.audio, audioSize, audioFile) { n -> done.addAndGet(n) }
                }
            } finally {
                ticker.cancel()
            }

            coroutineContext.ensureActive()
            val where = if (media.audio != null) {
                report(media, 97, "Merging video and audio…")
                writeToDownloads(fileName) { fd -> mux(videoFile, audioFile, fd) }
            } else {
                report(media, 99, "Saving…")
                writeToDownloads(fileName) { fd -> FileOutputStream(fd).use { out -> videoFile.inputStream().use { it.copyTo(out, 1 shl 16) } } }
            }
            _state.value = DownloadState.Done(media.title, where)
            notifyDone(media.title.ifBlank { "${media.site.label} video" }, "Saved to $where")
        } finally {
            videoFile.delete()
            audioFile.delete()
        }
    }

    // ------------------------------------------------------------- transfer

    /** [total] is -1 when unknown; [ranged] says whether the server honours byte ranges. */
    private data class Size(val total: Long, val ranged: Boolean)

    private fun request(stream: Stream, start: Long? = null, end: Long? = null): Request {
        val url = if (start != null && stream.rangeMode == RangeMode.QUERY) "${stream.url}&range=$start-$end" else stream.url
        return Request.Builder().url(url).apply {
            stream.headers.forEach { (k, v) -> header(k, v) }
            if (start != null && stream.rangeMode == RangeMode.HEADER) header("Range", "bytes=$start-$end")
        }.build()
    }

    private fun sizeOf(stream: Stream): Size {
        // googlevideo publishes the length and only does query ranges.
        if (stream.rangeMode == RangeMode.QUERY) return Size(if (stream.bytes > 0) stream.bytes else -1, stream.bytes > 0)
        return try {
            Http.client.newCall(request(stream, 0, 0)).execute().use { resp ->
                when (resp.code) {
                    206 -> {
                        val total = resp.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1
                        Size(if (total > 0) total else stream.bytes.takeIf { it > 0 } ?: -1, total > 0)
                    }
                    in 200..299 -> Size(resp.body?.contentLength()?.takeIf { it > 0 } ?: -1, false)
                    else -> throw IOException("HTTP ${resp.code} from the video server")
                }
            }
        } catch (e: IOException) {
            throw e
        }
    }

    private suspend fun fetch(stream: Stream, size: Size, dest: File, onBytes: (Long) -> Unit) {
        if (size.ranged && size.total > 0) {
            fetchParallel(stream, size.total, dest, onBytes)
        } else if (stream.rangeMode == RangeMode.QUERY) {
            fetchQuerySequential(stream, dest, onBytes)
        } else {
            fetchWhole(stream, dest, onBytes)
        }
    }

    private suspend fun fetchParallel(stream: Stream, total: Long, dest: File, onBytes: (Long) -> Unit) {
        val chunks = ((total + CHUNK_BYTES - 1) / CHUNK_BYTES).toInt()
        val next = AtomicInteger(0)
        RandomAccessFile(dest, "rw").use { raf ->
            raf.setLength(total)
            val channel = raf.channel
            coroutineScope {
                repeat(minOf(WORKERS, chunks)) {
                    launch(Dispatchers.IO) {
                        while (true) {
                            val i = next.getAndIncrement()
                            if (i >= chunks) break
                            val start = i * CHUNK_BYTES
                            val end = minOf(start + CHUNK_BYTES, total) - 1
                            val bytes = fetchRange(stream, start, end)
                            val buf = ByteBuffer.wrap(bytes)
                            var pos = start
                            while (buf.hasRemaining()) pos += channel.write(buf, pos)
                            onBytes(bytes.size.toLong())
                        }
                    }
                }
            }
        }
    }

    /** One byte range, buffered whole so a retry never writes half a chunk twice. */
    private suspend fun fetchRange(stream: Stream, start: Long, end: Long): ByteArray {
        val want = (end - start + 1).toInt()
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            try {
                val bytes = Http.client.newCall(request(stream, start, end)).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} at byte $start")
                    if (stream.rangeMode == RangeMode.HEADER && resp.code != 206) {
                        throw IOException("server stopped honouring ranges at byte $start")
                    }
                    resp.body?.bytes() ?: throw IOException("empty chunk at byte $start")
                }
                if (bytes.size != want) throw IOException("short chunk at byte $start (${bytes.size} of $want)")
                return bytes
            } catch (e: IOException) {
                attempt++
                if (attempt >= MAX_ATTEMPTS) throw e
                delay(400L * (1L shl (attempt - 1)))
            }
        }
    }

    /** googlevideo without a published length: walk forward until a slice comes back short. */
    private suspend fun fetchQuerySequential(stream: Stream, dest: File, onBytes: (Long) -> Unit) {
        FileOutputStream(dest).use { out ->
            var pos = 0L
            while (true) {
                val bytes = try {
                    fetchRangeLenient(stream, pos, pos + CHUNK_BYTES - 1)
                } catch (e: IOException) {
                    if (pos > 0) break else throw e
                }
                if (bytes.isEmpty()) break
                out.write(bytes)
                pos += bytes.size
                onBytes(bytes.size.toLong())
                if (bytes.size < CHUNK_BYTES) break
            }
        }
    }

    private suspend fun fetchRangeLenient(stream: Stream, start: Long, end: Long): ByteArray {
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            try {
                return Http.client.newCall(request(stream, start, end)).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} at byte $start")
                    resp.body?.bytes() ?: ByteArray(0)
                }
            } catch (e: IOException) {
                attempt++
                if (attempt >= MAX_ATTEMPTS) throw e
                delay(400L * (1L shl (attempt - 1)))
            }
        }
    }

    /** No range support: one streamed GET, retried from scratch if it dies. */
    private suspend fun fetchWhole(stream: Stream, dest: File, onBytes: (Long) -> Unit) {
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            var written = 0L
            try {
                Http.client.newCall(request(stream)).execute().use { resp ->
                    requireOk(resp)
                    val body = resp.body ?: throw IOException("empty response")
                    FileOutputStream(dest).use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(1 shl 16)
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                written += n
                                onBytes(n.toLong())
                            }
                        }
                    }
                }
                return
            } catch (e: IOException) {
                onBytes(-written) // take back the progress from the failed attempt
                attempt++
                if (attempt >= MAX_ATTEMPTS) throw e
                delay(400L * (1L shl (attempt - 1)))
            }
        }
    }

    private fun requireOk(resp: Response) {
        if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} from the video server")
    }

    // ---------------------------------------------------------------- saving

    /** Creates [fileName] in Downloads, lets [write] fill it, and returns where it landed. */
    private fun writeToDownloads(fileName: String, write: (FileDescriptor) -> Unit): String {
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
                contentResolver.openFileDescriptor(uri, "rw")?.use { pfd -> write(pfd.fileDescriptor) }
                    ?: throw IOException("couldn't open the output file")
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
        FileOutputStream(target).use { write(it.fd) }
        MediaScannerConnection.scanFile(this, arrayOf(target.absolutePath), arrayOf("video/mp4"), null)
        return "Downloads/$fileName"
    }

    /**
     * Straight remux: the tracks are already H.264 and AAC, so samples are copied
     * into one MP4 without re-encoding.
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

    // --------------------------------------------------------- notifications

    private var lastShown = -2

    private fun report(media: Media, percent: Int, note: String) {
        _state.value = DownloadState.Active(media.title, media.site, percent, note)
        // Only whole-percent changes reach the notification shade; more often
        // makes it flicker and costs more than the download.
        if (percent == lastShown && percent >= 0) return
        lastShown = percent
        notifications.notify(PROGRESS_NOTIFICATION_ID, progressNotification(media.title, percent, note))
    }

    private fun goForeground(notification: Notification) {
        ServiceCompat.startForeground(
            this,
            PROGRESS_NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
    }

    private fun progressNotification(title: String, percent: Int, note: String): Notification {
        val cancel = PendingIntent.getService(
            this,
            0,
            Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title.ifBlank { "Pak-man download" })
            .setContentText(note)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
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
                .setSmallIcon(if (failed) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done)
                .setContentTitle(title.ifBlank { "Pak-man download" })
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .build()
        )
    }
}
