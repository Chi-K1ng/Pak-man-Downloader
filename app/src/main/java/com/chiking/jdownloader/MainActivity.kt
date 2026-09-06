package com.chiking.jdownloader

import android.Manifest
import android.app.DownloadManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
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

        requestDownloadPermissions()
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

    /**
     * Progress for a YouTube download lives entirely in a notification, and on
     * API 28 and below the merged file is written straight to the public
     * Downloads folder, so both need asking for up front.
     */
    private fun requestDownloadPermissions() {
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            wanted += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            wanted += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        val missing = wanted.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1)
        }
    }

    private fun startResolve() {
        val raw = urlInput.text?.toString()?.trim().orEmpty()
        val url = extractUrl(raw)
        if (url == null) {
            setStatus("Enter a valid TikTok, Facebook, Instagram, or YouTube link.", error = true)
            return
        }

        val host = Uri.parse(url).host?.lowercase().orEmpty()
        val kind = when {
            "tiktok" in host -> Kind.TIKTOK
            "facebook" in host || "fb.watch" in host || host == "fb.com" || host.endsWith(".fb.com") -> Kind.FACEBOOK
            "instagram" in host || host == "instagr.am" -> Kind.INSTAGRAM
            YouTube.isYouTube(host) -> Kind.YOUTUBE
            else -> null
        }
        if (kind == null) {
            setStatus("Only TikTok, Facebook, Instagram, and YouTube links are supported.", error = true)
            return
        }

        setBusy(true)
        setStatus("Resolving video link…")
        videoTitle.visibility = View.GONE

        uiScope.launch {
            try {
                if (kind == Kind.YOUTUBE) {
                    // YouTube hands back separate video and audio streams, so the
                    // service downloads and merges them instead of DownloadManager.
                    val streams = withContext(Dispatchers.IO) { YouTube.resolve(client, url) }
                    YouTubeDownloadService.start(this@MainActivity, streams)
                    setStatus(
                        "Downloading ${streams.qualityLabel} — progress is in your notifications.",
                        success = true
                    )
                    showTitle(streams.title)
                    return@launch
                }
                val resolved = withContext(Dispatchers.IO) {
                    when (kind) {
                        Kind.TIKTOK -> resolveTikTok(url)
                        Kind.FACEBOOK -> resolveFacebook(url)
                        Kind.INSTAGRAM -> resolveInstagram(url)
                        Kind.YOUTUBE -> throw IllegalStateException("handled above")
                    }
                }
                enqueueDownload(resolved, kind)
                setStatus("Download started — check your notifications. Saving to Downloads.", success = true)
                showTitle(resolved.title)
            } catch (e: Exception) {
                setStatus("Couldn't get the video: ${e.message ?: "unknown error"}", error = true)
            } finally {
                setBusy(false)
            }
        }
    }

    private enum class Kind { TIKTOK, FACEBOOK, INSTAGRAM, YOUTUBE }

    private fun showTitle(title: String) {
        if (title.isBlank()) return
        videoTitle.text = title
        videoTitle.visibility = View.VISIBLE
    }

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

    /**
     * Instagram: public post/reel pages carry the direct MP4 URL in inline JSON.
     * The main page often withholds it from logged-out visitors, so fall back to
     * the embed page, which still includes it for public posts. Instagram serves
     * the original file, so there is no watermark to strip.
     */
    private fun resolveInstagram(url: String): ResolvedVideo {
        val (html, finalUrl) = httpGetWithFinalUrl(url)
        parseInstagram(html)?.let { return it }
        // Share links (/share/reel/…) redirect to the canonical post, so pull the
        // shortcode from wherever the fetch actually landed.
        val shortcode = Regex("/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)")
            .find(Uri.parse(finalUrl).path.orEmpty())?.groupValues?.get(1)
            ?: throw IllegalStateException("couldn't find a post ID in the link")
        val embedHtml = httpGet("https://www.instagram.com/p/$shortcode/embed/captioned/")
        return parseInstagram(embedHtml)
            ?: throw IllegalStateException("no downloadable video found — the post may be private or a photo")
    }

    private fun parseInstagram(html: String): ResolvedVideo? {
        // The stream JSON is itself a string inside another JSON blob, so the
        // quotes around video_url arrive backslash-escaped; \\? / \\* tolerate
        // both the plain and the escaped form. Unescaping twice undoes the
        // double layer (\\\/ -> \/ -> /); it's a no-op on already-clean URLs.
        val patterns = listOf(
            "\\\\?\"video_url\\\\?\":\\\\?\"(.*?)\\\\*\"",
            "property=\"og:video\" content=\"(.*?)\""
        )
        for (p in patterns) {
            val m = Regex(p).find(html) ?: continue
            val direct = unescapeJson(unescapeJson(m.groupValues[1])).replace("&amp;", "&")
            if (direct.startsWith("http")) {
                val title = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL).find(html)
                    ?.groupValues?.get(1)?.replace(Regex("\\s*[•|].*Instagram.*$"), "")?.trim().orEmpty()
                return ResolvedVideo(direct, title)
            }
        }
        return null
    }

    private fun httpGet(url: String, userAgent: String = DESKTOP_UA): String =
        httpGetWithFinalUrl(url, userAgent).first

    private fun httpGetWithFinalUrl(url: String, userAgent: String = DESKTOP_UA): Pair<String, String> {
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
            val body = resp.body?.string() ?: throw IllegalStateException("empty response")
            return body to resp.request.url.toString()
        }
    }

    private fun enqueueDownload(video: ResolvedVideo, kind: Kind) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val prefix = when (kind) {
            Kind.TIKTOK -> "TikTok"
            Kind.FACEBOOK -> "Facebook"
            Kind.INSTAGRAM -> "Instagram"
            Kind.YOUTUBE -> "YouTube"
        }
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
