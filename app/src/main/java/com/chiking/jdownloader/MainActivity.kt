package com.chiking.jdownloader

import android.app.DownloadManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var urlInput: EditText
    private lateinit var downloadButton: Button
    private lateinit var pasteButton: Button
    private lateinit var progress: LinearProgressIndicator
    private lateinit var statusText: TextView
    private lateinit var videoTitle: TextView

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val uiScope = CoroutineScope(Dispatchers.Main)

    companion object {
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlInput = findViewById(R.id.urlInput)
        downloadButton = findViewById(R.id.downloadButton)
        pasteButton = findViewById(R.id.pasteButton)
        progress = findViewById(R.id.progress)
        statusText = findViewById(R.id.statusText)
        videoTitle = findViewById(R.id.videoTitle)

        pasteButton.setOnClickListener {
            val clipboard = getSystemService(android.content.ClipboardManager::class.java)
            val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (!text.isNullOrBlank()) urlInput.setText(text.trim())
        }

        downloadButton.setOnClickListener { startResolve() }

        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val url = extractUrl(shared) ?: return
            urlInput.setText(url)
            startResolve()
        }
    }

    private fun extractUrl(text: String): String? =
        Regex("https?://\\S+").find(text)?.value

    private fun startResolve() {
        val raw = urlInput.text?.toString()?.trim().orEmpty()
        val url = extractUrl(raw)
        if (url == null) {
            setStatus("Enter a valid TikTok or Facebook link.", error = true)
            return
        }

        val host = Uri.parse(url).host?.lowercase().orEmpty()
        val kind = when {
            "tiktok" in host -> Kind.TIKTOK
            "facebook" in host || "fb.watch" in host || host == "fb.com" || host.endsWith(".fb.com") -> Kind.FACEBOOK
            else -> null
        }
        if (kind == null) {
            setStatus("Only TikTok and Facebook links are supported.", error = true)
            return
        }

        setBusy(true)
        setStatus("Resolving video link…")
        videoTitle.visibility = View.GONE

        uiScope.launch {
            try {
                val resolved = withContext(Dispatchers.IO) {
                    when (kind) {
                        Kind.TIKTOK -> resolveTikTok(url)
                        Kind.FACEBOOK -> resolveFacebook(url)
                    }
                }
                enqueueDownload(resolved, kind)
                setStatus("Download started — check your notifications. Saving to Downloads.", success = true)
                if (resolved.title.isNotBlank()) {
                    videoTitle.text = resolved.title
                    videoTitle.visibility = View.VISIBLE
                }
            } catch (e: Exception) {
                setStatus("Couldn't get the video: ${e.message ?: "unknown error"}", error = true)
            } finally {
                setBusy(false)
            }
        }
    }

    private enum class Kind { TIKTOK, FACEBOOK }

    private data class ResolvedVideo(val videoUrl: String, val title: String)

    /**
     * TikTok: tikwm.com's public API returns the original (watermark-free) source
     * that TikTok's own servers host; hd=1 asks for the HD variant when available.
     */
    private fun resolveTikTok(url: String): ResolvedVideo {
        val api = "https://www.tikwm.com/api/?url=${Uri.encode(url)}&hd=1"
        val body = httpGet(api)
        val json = JSONObject(body)
        if (json.optInt("code", -1) != 0) {
            throw IllegalStateException(json.optString("msg", "TikTok resolver rejected the link"))
        }
        val data = json.getJSONObject("data")
        var play = data.optString("hdplay").ifBlank { data.optString("play") }
        if (play.isBlank()) throw IllegalStateException("no video URL in response")
        if (play.startsWith("/")) play = "https://www.tikwm.com$play"
        return ResolvedVideo(play, data.optString("title"))
    }

    /**
     * Facebook: public video pages embed the direct stream URLs in inline JSON.
     * Prefer HD, fall back to SD. Only works for videos that are publicly visible.
     */
    private fun resolveFacebook(url: String): ResolvedVideo {
        val html = httpGet(url, userAgent = DESKTOP_UA)
        val patterns = listOf(
            "\"browser_native_hd_url\":\"(.*?)\"",
            "\"browser_native_sd_url\":\"(.*?)\"",
            "\"playable_url_quality_hd\":\"(.*?)\"",
            "\"playable_url\":\"(.*?)\""
        )
        for (p in patterns) {
            val m = Regex(p).find(html) ?: continue
            val direct = unescapeJson(m.groupValues[1])
            if (direct.startsWith("http")) {
                val title = Regex("<title>(.*?)</title>").find(html)
                    ?.groupValues?.get(1)?.replace("| Facebook", "")?.trim().orEmpty()
                return ResolvedVideo(direct, title)
            }
        }
        throw IllegalStateException("no downloadable stream found — the video may be private")
    }

    private fun unescapeJson(s: String): String {
        var out = s.replace("\\/", "/").replace("\\\\", "\\")
        out = Regex("\\\\u([0-9a-fA-F]{4})").replace(out) {
            it.groupValues[1].toInt(16).toChar().toString()
        }
        return out
    }

    private fun httpGet(url: String, userAgent: String = DESKTOP_UA): String {
        // Facebook returns HTTP 400 unless the request carries the full set of
        // browser navigation headers (Accept + Sec-Fetch-*), and only includes the
        // video stream JSON in the page when they are present.
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Upgrade-Insecure-Requests", "1")
            .header("Sec-Fetch-Site", "none")
            .header("Sec-Fetch-Mode", "navigate")
            .header("Sec-Fetch-User", "?1")
            .header("Sec-Fetch-Dest", "document")
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            return resp.body?.string() ?: throw IllegalStateException("empty response")
        }
    }

    private fun enqueueDownload(video: ResolvedVideo, kind: Kind) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val prefix = if (kind == Kind.TIKTOK) "TikTok" else "Facebook"
        val fileName = "Jdownloader_${prefix}_$stamp.mp4"

        val request = DownloadManager.Request(Uri.parse(video.videoUrl))
            .setTitle(fileName)
            .setDescription(video.title.ifBlank { "Jdownloader video" })
            .setMimeType("video/mp4")
            .addRequestHeader("User-Agent", DESKTOP_UA)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            .setAllowedOverMetered(true)

        val dm = getSystemService(DownloadManager::class.java)
        dm.enqueue(request)
    }

    private fun setBusy(busy: Boolean) {
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        downloadButton.isEnabled = !busy
    }

    private fun setStatus(message: String, error: Boolean = false, success: Boolean = false) {
        statusText.text = message
        statusText.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    error -> R.color.error
                    success -> R.color.success
                    else -> R.color.textSecondary
                }
            )
        )
    }
}
