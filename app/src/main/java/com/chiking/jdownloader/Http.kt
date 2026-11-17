package com.chiking.jdownloader

import android.webkit.CookieManager
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * One HTTP client for the whole app. Sharing it keeps TCP/TLS connections warm
 * between the resolve step and the download, and lets parallel range requests
 * reuse the same HTTP/2 connection instead of each opening a new one.
 */
object Http {

    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36"

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; SM-S911B) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/142.0.0.0 Mobile Safari/537.36"

    /**
     * Session cookies for sites that hand them out on the page and then demand
     * them back on the media request (TikTok's direct play URLs 403 without the
     * cookie from the page that issued them). Memory only, never written to disk.
     */
    private val sessionCookies = object : CookieJar {
        private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (Accounts.isLoginHost(url.host)) return // signed-in sites use the WebView store
            val list = store.getOrPut(url.topPrivateDomain() ?: url.host) { mutableListOf() }
            synchronized(list) {
                cookies.forEach { c -> list.removeAll { it.name == c.name }; list.add(c) }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val list = store[url.topPrivateDomain() ?: url.host] ?: return emptyList()
            val now = System.currentTimeMillis()
            return synchronized(list) { list.filter { it.expiresAt > now && it.matches(url) } }
        }
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .retryOnConnectionFailure(true)
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .cookieJar(sessionCookies)
        .addInterceptor { chain ->
            // Signed-in cookies (from the in-app Facebook / Instagram login) are
            // attached here and only here: only to those sites' own hosts.
            val req = chain.request()
            val signedIn = Accounts.cookieHeaderFor(req.url.host)
            if (signedIn != null && req.header("Cookie") == null) {
                chain.proceed(req.newBuilder().header("Cookie", signedIn).build())
            } else {
                chain.proceed(req)
            }
        }
        .build()

    /** A page request that looks like a real browser navigation. */
    fun page(url: String, userAgent: String = DESKTOP_UA): Request.Builder =
        Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Upgrade-Insecure-Requests", "1")
            .header("Sec-Fetch-Site", "none")
            .header("Sec-Fetch-Mode", "navigate")
            .header("Sec-Fetch-User", "?1")
            .header("Sec-Fetch-Dest", "document")

    /** Fetches a page body plus the URL it finally landed on after redirects. */
    fun getPage(url: String, userAgent: String = DESKTOP_UA): Pair<String, String> =
        client.newCall(page(url, userAgent).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val body = resp.body?.string() ?: throw IllegalStateException("empty response")
            body to resp.request.url.toString()
        }

    fun getText(request: Request): String =
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body?.string() ?: throw IllegalStateException("empty response")
        }
}

/**
 * The in-app Facebook / Instagram sign-in. Logging in happens on the sites' own
 * pages inside a WebView ([LoginActivity]); the app never sees the password.
 * The resulting session cookies live in the WebView cookie store, which is in
 * this app's private storage, and are only ever sent back to the same site.
 */
object Accounts {

    enum class Site(val label: String, val loginUrl: String, val home: String, val sessionCookie: String) {
        FACEBOOK("Facebook", "https://m.facebook.com/login/", "https://www.facebook.com", "c_user"),
        INSTAGRAM("Instagram", "https://www.instagram.com/accounts/login/", "https://www.instagram.com", "sessionid"),
        // The new reddit.com login is a web-component app that renders blank in
        // an Android WebView; old.reddit's plain form signs into the same
        // account and sets the same .reddit.com session cookie.
        REDDIT("Reddit", "https://old.reddit.com/login", "https://www.reddit.com", "reddit_session")
    }

    private fun siteFor(host: String): Site? {
        val h = host.lowercase()
        return when {
            h == "facebook.com" || h.endsWith(".facebook.com") -> Site.FACEBOOK
            h == "instagram.com" || h.endsWith(".instagram.com") -> Site.INSTAGRAM
            // Only reddit.com itself: the video CDN (v.redd.it) never gets the session.
            h == "reddit.com" || h.endsWith(".reddit.com") -> Site.REDDIT
            else -> null
        }
    }

    fun isLoginHost(host: String): Boolean = siteFor(host) != null

    fun isSignedIn(site: Site): Boolean =
        cookies(site)?.split(';')?.any { it.trim().startsWith(site.sessionCookie + "=") } == true

    /** The Cookie header for a request to [host], only if that host belongs to a signed-in site. */
    fun cookieHeaderFor(host: String): String? {
        val site = siteFor(host) ?: return null
        return if (isSignedIn(site)) cookies(site) else null
    }

    /** A named cookie's value for a signed-in site (e.g. Instagram's csrftoken). */
    fun cookieValue(site: Site, name: String): String? =
        cookies(site)?.split(';')?.map { it.trim() }
            ?.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')

    fun signOut(site: Site, done: () -> Unit) {
        val cm = CookieManager.getInstance()
        val raw = cm.getCookie(site.home).orEmpty()
        val domain = site.home.removePrefix("https://www")
        raw.split(';').map { it.trim().substringBefore('=') }.filter { it.isNotBlank() }.forEach { name ->
            // Expire each cookie on both the bare and the www domain.
            cm.setCookie(site.home, "$name=; Max-Age=0; Path=/; Domain=$domain")
            cm.setCookie(site.home, "$name=; Max-Age=0; Path=/")
        }
        cm.flush()
        done()
    }

    private fun cookies(site: Site): String? =
        try {
            CookieManager.getInstance().getCookie(site.home)
        } catch (e: Exception) {
            null // WebView missing or updating: behave as signed out.
        }
}
