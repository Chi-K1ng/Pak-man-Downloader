package com.chiking.jdownloader

import android.net.Uri
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Resolves a YouTube link to a pair of direct stream URLs.
 *
 * Unlike the other three sites, YouTube no longer publishes progressive
 * (video+audio in one file) formats at all — everything is adaptive, so a
 * playable download means fetching a video-only stream and an audio-only
 * stream and merging them. [YouTubeDownloadService] does that part.
 *
 * Format discovery goes through InnerTube's VISIONOS client, which is the one
 * that still answers with plain, un-ciphered URLs:
 *
 *  - the WEB client hides them behind a signature that can only be undone by
 *    running YouTube's obfuscated player JS, which would mean shipping a JS
 *    engine in the app;
 *  - the IOS and ANDROID clients now return either a bot check or URLs whose
 *    bytes 403 after the first range request.
 *
 * VISIONOS needs no player JS, so this stays two plain HTTP calls.
 */
object YouTube {

    /** The stream URLs are issued to this client, so byte fetches must reuse it. */
    const val CLIENT_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
            "(KHTML, like Gecko) Version/26.0 Safari/605.1.15"

    private const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private const val PLAYER_ENDPOINT = "https://www.youtube.com/youtubei/v1/player"
    private const val CLIENT_NAME = "VISIONOS"
    private const val CLIENT_VERSION = "1.02"
    private const val CLIENT_ID = "101"

    /** Highest resolution we merge. Above this, files grow fast for little gain on a phone. */
    private const val MAX_HEIGHT = 1080

    // Without a visitor token the player call comes back "Sign in to confirm
    // you're not a bot". The token is not tied to any account and stays good for
    // hours, so one lookup serves every download until the process dies.
    @Volatile
    private var cachedVisitorData: String? = null

    data class Streams(
        val title: String,
        val qualityLabel: String,
        val videoUrl: String,
        val videoBytes: Long,
        val audioUrl: String,
        val audioBytes: Long
    )

    /** Pulls the video ID out of any of the link shapes YouTube hands out. */
    fun videoId(url: String): String? {
        val uri = Uri.parse(url)
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty()
        if (host == "youtu.be" || host.endsWith(".youtu.be")) {
            return path.trim('/').substringBefore('/').ifBlank { null }
        }
        uri.getQueryParameter("v")?.let { if (it.isNotBlank()) return it }
        // /shorts/, /embed/, /live/ and the legacy /v/ all carry the ID in the path.
        return Regex("/(?:shorts|embed|live|v)/([A-Za-z0-9_-]{6,})")
            .find(path)?.groupValues?.get(1)
    }

    fun isYouTube(host: String): Boolean =
        host == "youtu.be" || host.endsWith(".youtu.be") ||
            host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com")

    fun resolve(client: OkHttpClient, url: String): Streams {
        val id = videoId(url) ?: throw IllegalStateException("couldn't find a video ID in the link")
        val player = requestPlayer(client, id)

        val status = player.optJSONObject("playabilityStatus")
        val state = status?.optString("status").orEmpty()
        if (state != "OK") {
            val reason = status?.optString("reason").orEmpty()
            throw IllegalStateException(reason.ifBlank { "YouTube won't serve this video ($state)" })
        }

        val formats = player.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats")
            ?: throw IllegalStateException("no streams in the response")

        var video: JSONObject? = null
        var audio: JSONObject? = null
        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            if (f.optString("url").isBlank()) continue
            val mime = f.optString("mimeType")
            when {
                // H.264 + AAC specifically: those are the two codecs MediaMuxer can
                // drop into an MP4 without re-encoding, and they play on anything.
                mime.startsWith("video/mp4") && mime.contains("avc1") ->
                    if (f.optInt("height") in 1..MAX_HEIGHT && isBetterVideo(f, video)) video = f
                mime.startsWith("audio/mp4") && mime.contains("mp4a") ->
                    if (isBetterAudio(f, audio)) audio = f
            }
        }

        val v = video ?: throw IllegalStateException("no H.264 video stream at or below ${MAX_HEIGHT}p")
        val a = audio ?: throw IllegalStateException("no AAC audio stream")

        val details = player.optJSONObject("videoDetails")
        return Streams(
            title = details?.optString("title").orEmpty(),
            qualityLabel = v.optString("qualityLabel").ifBlank { "${v.optInt("height")}p" },
            videoUrl = v.getString("url"),
            videoBytes = v.optString("contentLength").toLongOrNull() ?: 0L,
            audioUrl = a.getString("url"),
            audioBytes = a.optString("contentLength").toLongOrNull() ?: 0L
        )
    }

    private fun isBetterVideo(candidate: JSONObject, current: JSONObject?): Boolean {
        if (current == null) return true
        val ch = candidate.optInt("height")
        val uh = current.optInt("height")
        if (ch != uh) return ch > uh
        return candidate.optInt("bitrate") > current.optInt("bitrate")
    }

    private fun isBetterAudio(candidate: JSONObject, current: JSONObject?): Boolean {
        if (current == null) return true
        return candidate.optInt("bitrate") > current.optInt("bitrate")
    }

    private fun requestPlayer(client: OkHttpClient, videoId: String): JSONObject {
        val visitor = visitorData(client)
        val clientContext = JSONObject()
            .put("clientName", CLIENT_NAME)
            .put("clientVersion", CLIENT_VERSION)
            .put("deviceMake", "Apple")
            .put("deviceModel", "RealityDevice17,1")
            .put("osName", "visionOS")
            .put("osVersion", "26.5.23O471")
            .put("hl", "en")
            .put("gl", "US")
        if (visitor != null) clientContext.put("visitorData", visitor)

        val payload = JSONObject()
            .put("context", JSONObject().put("client", clientContext))
            .put("videoId", videoId)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)

        val builder = Request.Builder()
            .url(PLAYER_ENDPOINT)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .header("User-Agent", CLIENT_UA)
            .header("X-YouTube-Client-Name", CLIENT_ID)
            .header("X-YouTube-Client-Version", CLIENT_VERSION)
        if (visitor != null) builder.header("X-Goog-Visitor-Id", visitor)

        client.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("player API returned HTTP ${resp.code}")
            val body = resp.body?.string() ?: throw IllegalStateException("empty player response")
            return JSONObject(body)
        }
    }

    private fun visitorData(client: OkHttpClient): String? {
        cachedVisitorData?.let { return it }
        return try {
            val request = Request.Builder()
                .url("https://www.youtube.com/")
                .header("User-Agent", WEB_UA)
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
            val html = client.newCall(request).execute().use { it.body?.string().orEmpty() }
            Regex("\"visitorData\":\"(.*?)\"").find(html)
                ?.groupValues?.get(1)
                ?.let { unescapeJson(it) }
                ?.takeIf { it.isNotBlank() }
                ?.also { cachedVisitorData = it }
        } catch (e: Exception) {
            null // The player call is still worth attempting without one.
        }
    }
}
