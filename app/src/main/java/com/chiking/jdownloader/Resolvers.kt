package com.chiking.jdownloader

import android.net.Uri
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger

/** Every site Pak-man can download from. [label] is used in file names and messages. */
enum class Site(val label: String) {
    TIKTOK("TikTok"),
    FACEBOOK("Facebook"),
    INSTAGRAM("Instagram"),
    YOUTUBE("YouTube"),
    REDDIT("Reddit"),
    SNAPCHAT("Snapchat");

    companion object {
        fun of(url: String): Site? {
            val host = Uri.parse(url).host?.lowercase().orEmpty()
            fun on(domain: String) = host == domain || host.endsWith(".$domain")
            return when {
                on("tiktok.com") -> TIKTOK
                on("facebook.com") || on("fb.watch") || on("fb.com") -> FACEBOOK
                on("instagram.com") || on("instagr.am") -> INSTAGRAM
                YouTube.isYouTube(host) -> YOUTUBE
                on("reddit.com") || on("redd.it") -> REDDIT
                on("snapchat.com") -> SNAPCHAT
                else -> null
            }
        }
    }
}

/**
 * How a byte range is asked for. Normal CDNs take a `Range:` header;
 * googlevideo ignores that and wants `&range=a-b` in the query instead.
 */
enum class RangeMode { HEADER, QUERY }

/** One downloadable track. [bytes] is 0 when the site doesn't say up front. */
data class Stream(
    val url: String,
    val bytes: Long = 0L,
    val rangeMode: RangeMode = RangeMode.HEADER,
    val headers: Map<String, String> = mapOf("User-Agent" to Http.DESKTOP_UA)
)

/**
 * A resolved video. When [audio] is set the site serves picture and sound as
 * separate files (YouTube, Reddit) and the two get merged after downloading.
 */
data class Media(
    val site: Site,
    val title: String,
    val video: Stream,
    val audio: Stream? = null,
    val quality: String = ""
)

class NeedsSignIn(val site: Accounts.Site, message: String) : IllegalStateException(message)

object Resolvers {

    fun resolve(url: String): Media {
        val site = Site.of(url) ?: throw IllegalStateException("unsupported link")
        return when (site) {
            Site.TIKTOK -> tiktok(url)
            Site.FACEBOOK -> facebook(url)
            Site.INSTAGRAM -> instagram(url)
            Site.YOUTUBE -> youtube(url)
            Site.REDDIT -> reddit(url)
            Site.SNAPCHAT -> snapchat(url)
        }
    }

    // ---------------------------------------------------------------- TikTok

    /**
     * TikTok's own web page embeds the clean (no watermark) play address. That is
     * the fast path: no third party in the middle. The play URL only answers when
     * the request carries the cookies from that same page load plus a TikTok
     * Referer, which the shared client's session cookie jar takes care of.
     * tikwm.com is kept as the fallback for when TikTok changes its page.
     */
    private fun tiktok(url: String): Media {
        val direct = runCatching { tiktokFromPage(url) }
        direct.getOrNull()?.let { return it }
        return runCatching { tiktokFromTikwm(url) }.getOrElse { tikwmError ->
            throw IllegalStateException(
                tikwmError.message ?: direct.exceptionOrNull()?.message ?: "TikTok wouldn't give up the video"
            )
        }
    }

    private fun tiktokFromPage(url: String): Media {
        val (html, _) = Http.getPage(url)
        val blob = Regex(
            "<script id=\"__UNIVERSAL_DATA_FOR_REHYDRATION__\"[^>]*>(.*?)</script>",
            RegexOption.DOT_MATCHES_ALL
        ).find(html)?.groupValues?.get(1) ?: throw IllegalStateException("no video data on the page")
        val item = JSONObject(blob).optJSONObject("__DEFAULT_SCOPE__")
            ?.optJSONObject("webapp.video-detail")
            ?.optJSONObject("itemInfo")?.optJSONObject("itemStruct")
            ?: throw IllegalStateException("video details missing")
        val video = item.optJSONObject("video") ?: throw IllegalStateException("not a video post")

        // bitrateInfo lists every rendition; take the highest bitrate one.
        var best: String? = null
        var bestRate = -1
        val renditions = video.optJSONArray("bitrateInfo") ?: JSONArray()
        for (i in 0 until renditions.length()) {
            val r = renditions.optJSONObject(i) ?: continue
            val list = r.optJSONObject("PlayAddr")?.optJSONArray("UrlList") ?: continue
            val u = list.optString(0)
            if (u.isNotBlank() && r.optInt("Bitrate") > bestRate) {
                best = u
                bestRate = r.optInt("Bitrate")
            }
        }
        val play = best ?: video.optString("playAddr").ifBlank { null }
            ?: throw IllegalStateException("no play address")
        return Media(
            Site.TIKTOK,
            item.optString("desc"),
            Stream(play, headers = mapOf("User-Agent" to Http.DESKTOP_UA, "Referer" to "https://www.tiktok.com/"))
        )
    }

    private fun tiktokFromTikwm(url: String): Media {
        val api = "https://www.tikwm.com/api/?url=${Uri.encode(url)}&hd=1"
        val json = JSONObject(Http.getText(Request.Builder().url(api).header("User-Agent", Http.DESKTOP_UA).build()))
        if (json.optInt("code", -1) != 0) {
            throw IllegalStateException(json.optString("msg", "TikTok resolver rejected the link"))
        }
        val data = json.getJSONObject("data")
        var play = data.optString("hdplay").ifBlank { data.optString("play") }
        if (play.isBlank()) throw IllegalStateException("no video URL in response")
        if (play.startsWith("/")) play = "https://www.tikwm.com$play"
        return Media(Site.TIKTOK, data.optString("title"), Stream(play))
    }

    // -------------------------------------------------------------- Facebook

    /**
     * Facebook video pages embed the direct MP4 URLs in inline JSON. Signed in,
     * the same page also includes them for videos only your account can see
     * (friends-only posts, private groups): the cookies ride along automatically.
     */
    private fun facebook(url: String): Media {
        val (html, _) = Http.getPage(url)
        val title = Regex("<title>(.*?)</title>").find(html)
            ?.groupValues?.get(1)?.replace("| Facebook", "")?.trim().orEmpty()

        // Newer pages: "progressive_urls":[{"progressive_url":"…","metadata":{"quality":"HD"}}]
        val progressive = Regex("\"progressive_url\":\"(.*?)\".{0,200}?\"quality\":\"(HD|SD)\"")
            .findAll(html).map { it.groupValues[1] to it.groupValues[2] }.toList()
        val pick = progressive.firstOrNull { it.second == "HD" } ?: progressive.firstOrNull()
        if (pick != null) {
            val direct = unescapeJson(pick.first)
            if (direct.startsWith("http")) return Media(Site.FACEBOOK, title, Stream(direct), quality = pick.second)
        }

        val patterns = listOf(
            "\"browser_native_hd_url\":\"(.*?)\"",
            "\"playable_url_quality_hd\":\"(.*?)\"",
            "\"hd_src\":\"(.*?)\"",
            "\"browser_native_sd_url\":\"(.*?)\"",
            "\"playable_url\":\"(.*?)\"",
            "\"sd_src\":\"(.*?)\""
        )
        for (p in patterns) {
            val m = Regex(p).find(html) ?: continue
            val direct = unescapeJson(m.groupValues[1])
            if (direct.startsWith("http")) return Media(Site.FACEBOOK, title, Stream(direct))
        }
        if (!Accounts.isSignedIn(Accounts.Site.FACEBOOK)) {
            throw NeedsSignIn(
                Accounts.Site.FACEBOOK,
                "no public video found — if it's private, sign in to Facebook below and try again"
            )
        }
        throw IllegalStateException("no downloadable video found — your account may not have access to it")
    }

    // ------------------------------------------------------------- Instagram

    private const val IG_APP_ID = "936619743392459"
    private const val SHORTCODE_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /**
     * Signed in, Instagram's own media-info API is the reliable path and works for
     * private accounts you follow. Signed out, public posts still carry the MP4
     * URL in the page or its embed version.
     */
    private fun instagram(url: String): Media {
        val (html, finalUrl) = Http.getPage(url)
        val shortcode = Regex("/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)")
            .find(Uri.parse(finalUrl).path.orEmpty())?.groupValues?.get(1)

        if (shortcode != null && Accounts.isSignedIn(Accounts.Site.INSTAGRAM)) {
            runCatching { instagramApi(shortcode) }.getOrNull()?.let { return it }
        }
        parseInstagram(html)?.let { return it }
        if (shortcode == null) throw IllegalStateException("couldn't find a post ID in the link")
        val (embed, _) = Http.getPage("https://www.instagram.com/p/$shortcode/embed/captioned/")
        parseInstagram(embed)?.let { return it }

        if (!Accounts.isSignedIn(Accounts.Site.INSTAGRAM)) {
            throw NeedsSignIn(
                Accounts.Site.INSTAGRAM,
                "no public video found — if it's private (or Instagram is blocking logged-out downloads), sign in to Instagram below and try again"
            )
        }
        throw IllegalStateException("no downloadable video found — the post may be a photo, or your account can't see it")
    }

    private fun instagramApi(shortcode: String): Media? {
        // Shortcodes are the media ID written in base 64; private posts append
        // extra characters after the first 11, which aren't part of the ID.
        var id = BigInteger.ZERO
        for (c in shortcode.take(11)) {
            val v = SHORTCODE_ALPHABET.indexOf(c)
            if (v < 0) return null
            id = id.shiftLeft(6).add(BigInteger.valueOf(v.toLong()))
        }
        val request = Request.Builder()
            .url("https://www.instagram.com/api/v1/media/$id/info/")
            .header("User-Agent", Http.DESKTOP_UA)
            .header("X-IG-App-ID", IG_APP_ID)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Referer", "https://www.instagram.com/p/$shortcode/")
            .apply { Accounts.cookieValue(Accounts.Site.INSTAGRAM, "csrftoken")?.let { header("X-CSRFToken", it) } }
            .build()
        val item = JSONObject(Http.getText(request)).optJSONArray("items")?.optJSONObject(0) ?: return null
        val withVideo = if (item.has("video_versions")) item else {
            val carousel = item.optJSONArray("carousel_media") ?: return null
            (0 until carousel.length()).map { carousel.optJSONObject(it) }.firstOrNull { it?.has("video_versions") == true }
                ?: return null
        }
        val versions = withVideo.optJSONArray("video_versions") ?: return null
        var bestUrl: String? = null
        var bestArea = -1
        for (i in 0 until versions.length()) {
            val v = versions.optJSONObject(i) ?: continue
            val area = v.optInt("width") * v.optInt("height")
            if (area > bestArea && v.optString("url").isNotBlank()) {
                bestArea = area
                bestUrl = v.optString("url")
            }
        }
        val caption = item.optJSONObject("caption")?.optString("text").orEmpty()
        return Media(Site.INSTAGRAM, caption.take(120), Stream(bestUrl ?: return null))
    }

    private fun parseInstagram(html: String): Media? {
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
                return Media(Site.INSTAGRAM, title, Stream(direct))
            }
        }
        return null
    }

    // --------------------------------------------------------------- YouTube

    private fun youtube(url: String): Media {
        val s = YouTube.resolve(Http.client, url)
        val headers = mapOf("User-Agent" to YouTube.CLIENT_UA)
        return Media(
            Site.YOUTUBE,
            s.title,
            Stream(s.videoUrl, s.videoBytes, RangeMode.QUERY, headers),
            Stream(s.audioUrl, s.audioBytes, RangeMode.QUERY, headers),
            s.qualityLabel
        )
    }

    // ---------------------------------------------------------------- Reddit

    /** Reddit asks API clients for a descriptive User-Agent and rate-limits generic ones. */
    private const val REDDIT_UA = "android:com.chiking.pakman:v2.0 (open-source video downloader)"

    /**
     * Reddit-hosted videos (v.redd.it) are DASH: a video-only MP4 and a separate
     * audio MP4, merged after download just like YouTube. Share links
     * (/r/x/s/…, redd.it, v.redd.it) are redirects, so the post ID is read from
     * wherever the redirect chain ends up.
     */
    private fun reddit(url: String): Media {
        val postId = redditPostId(url) ?: run {
            val landed = Http.client.newCall(Http.page(url).header("User-Agent", REDDIT_UA).build())
                .execute().use { it.request.url.toString() }
            redditPostId(landed)
        } ?: throw IllegalStateException("couldn't find a Reddit post in the link")

        // Signed in, the session cookie rides along on these requests (see Http),
        // which is what unlocks 18+ posts and gets past Reddit's block on
        // anonymous API traffic.
        val signedIn = Accounts.isSignedIn(Accounts.Site.REDDIT)
        var lastError: Exception? = null
        for (host in listOf("www.reddit.com", "old.reddit.com")) {
            try {
                val request = Request.Builder()
                    .url("https://$host/comments/$postId.json?raw_json=1")
                    // A signed-in session came from a browser, so keep looking like one.
                    .header("User-Agent", if (signedIn) Http.MOBILE_UA else REDDIT_UA)
                    .header("Accept", "application/json")
                    .build()
                val listing = JSONArray(Http.getText(request))
                var post = listing.getJSONObject(0).getJSONObject("data")
                    .getJSONArray("children").getJSONObject(0).getJSONObject("data")
                post.optJSONArray("crosspost_parent_list")?.optJSONObject(0)?.let { post = it }
                return redditMedia(post)
            } catch (e: NeedsSignIn) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (!signedIn) {
            throw NeedsSignIn(
                Accounts.Site.REDDIT,
                "Reddit wouldn't show this post (${lastError?.message ?: "no answer"}) — it may be 18+ or Reddit is blocking logged-out downloads. Sign in to Reddit below and try again"
            )
        }
        throw IllegalStateException(lastError?.message ?: "Reddit didn't answer")
    }

    private fun redditPostId(url: String): String? =
        Regex("/comments/([a-z0-9]+)").find(url)?.groupValues?.get(1)
            ?: Uri.parse(url).let { u ->
                if (u.host?.lowercase() == "redd.it") u.path?.trim('/')?.takeIf { it.matches(Regex("[a-z0-9]+")) } else null
            }

    private fun redditMedia(post: JSONObject): Media {
        val title = post.optString("title")
        val rv = post.optJSONObject("secure_media")?.optJSONObject("reddit_video")
            ?: post.optJSONObject("media")?.optJSONObject("reddit_video")
            ?: post.optJSONObject("preview")?.optJSONObject("reddit_video_preview")

        if (rv == null) {
            // A post that just links to a video somewhere else Pak-man supports.
            val dest = post.optString("url_overridden_by_dest").ifBlank { post.optString("url") }
            if (dest.isNotBlank() && Site.of(dest) != null && Site.of(dest) != Site.REDDIT) return resolve(dest)
            throw IllegalStateException("this Reddit post has no video")
        }

        val fallback = rv.optString("fallback_url").substringBefore('?')
        if (fallback.isBlank()) throw IllegalStateException("Reddit didn't list a video file")
        val headers = mapOf("User-Agent" to REDDIT_UA)
        val video = Stream(fallback, headers = headers)
        val quality = rv.optInt("height").takeIf { it > 0 }?.let { "${it}p" }.orEmpty()

        val audio = if (rv.optBoolean("has_audio", true) && !rv.optBoolean("is_gif")) {
            redditAudioUrl(rv, fallback)?.let { Stream(it, headers = headers) }
        } else null
        return Media(Site.REDDIT, title, video, audio, quality)
    }

    /** The audio track's file name has changed over the years, so read it from the DASH manifest. */
    private fun redditAudioUrl(rv: JSONObject, videoUrl: String): String? {
        val base = videoUrl.substringBeforeLast('/') + "/"
        val dash = rv.optString("dash_url")
        if (dash.isNotBlank()) {
            runCatching {
                val mpd = Http.getText(Request.Builder().url(dash).header("User-Agent", REDDIT_UA).build())
                Regex("<BaseURL>(.*?)</BaseURL>").findAll(mpd).map { it.groupValues[1] }
                    .filter { it.contains("audio", ignoreCase = true) }
                    .maxByOrNull { Regex("(\\d+)").find(it)?.value?.toIntOrNull() ?: 0 }
            }.getOrNull()?.let { return if (it.startsWith("http")) it else base + it }
        }
        // No manifest: try the names Reddit has used, best quality first.
        for (name in listOf("DASH_AUDIO_128.mp4", "DASH_AUDIO_64.mp4", "DASH_audio.mp4", "audio")) {
            val ok = runCatching {
                Http.client.newCall(
                    Request.Builder().url(base + name).head().header("User-Agent", REDDIT_UA).build()
                ).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (ok) return base + name
        }
        return null // Some Reddit videos really are silent.
    }

    // -------------------------------------------------------------- Snapchat

    /**
     * Public Snapchat content only: Spotlight videos and public stories/profiles.
     * The page lists the video file in its structured data (contentUrl) or in its
     * Next.js page data (mediaUrl). Private snaps and chats are not reachable.
     */
    private fun snapchat(url: String): Media {
        val (html, _) = Http.getPage(url, Http.MOBILE_UA)
        val title = Regex("<meta property=\"og:title\" content=\"(.*?)\"").find(html)?.groupValues?.get(1)
            ?.replace("&#x27;", "'")?.replace("&amp;", "&").orEmpty()
        val patterns = listOf(
            "\"contentUrl\":\"(https?:[^\"]+)\"",
            "\"mediaUrl\":\"(https?:[^\"]+)\"",
            "property=\"og:video\" content=\"(https?:[^\"]+)\""
        )
        for (p in patterns) {
            val m = Regex(p).find(html) ?: continue
            val direct = unescapeJson(m.groupValues[1]).replace("&amp;", "&")
            if (direct.startsWith("http")) return Media(Site.SNAPCHAT, title, Stream(direct, headers = mapOf("User-Agent" to Http.MOBILE_UA)))
        }
        throw IllegalStateException("no public video found — only public Spotlight videos and public stories can be downloaded")
    }
}
