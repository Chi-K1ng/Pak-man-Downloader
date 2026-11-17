package com.chiking.jdownloader

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat

/**
 * Shows Facebook's, Instagram's or Reddit's own login page. The password is
 * typed into their page, never into Pak-man; all the app keeps is the session
 * cookie the site sets afterwards, which stays in this app's private WebView
 * storage and is only sent back to that same site (see [Accounts] and [Http]).
 *
 * Sign-in is detected by polling for the session cookie once a second rather
 * than waiting for page-load events: these sites are single-page apps that log
 * in over XHR and may never fire another page load. A Done bar along the top
 * means a page that stalls (or goes blank) can never trap the user.
 */
class LoginActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_SITE = "site"
        private const val TAG = "PakManLogin"

        fun intent(context: Context, site: Accounts.Site): Intent =
            Intent(context, LoginActivity::class.java).putExtra(EXTRA_SITE, site.name)
    }

    private lateinit var site: Accounts.Site
    private lateinit var web: WebView
    private val handler = Handler(Looper.getMainLooper())
    private val poll = object : Runnable {
        override fun run() {
            if (checkSignedIn()) return
            handler.postDelayed(this, 1000)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        site = Accounts.Site.valueOf(intent.getStringExtra(EXTRA_SITE) ?: Accounts.Site.FACEBOOK.name)

        CookieManager.getInstance().setAcceptCookie(true)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true // all three login pages need it
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.javaScriptCanOpenWindowsAutomatically = true
            // The stock WebView UA carries "; wv", which some login pages serve
            // a blank or "use the app" page to. Present as regular mobile Chrome.
            settings.userAgentString = Http.MOBILE_UA
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    checkSignedIn()
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) Log.w(TAG, "page error ${error.errorCode} ${error.description} on ${request.url.host}")
                }
            }
            // Without a ChromeClient, pages that rely on dialogs, popups or
            // progress callbacks can stall; it also surfaces console errors.
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        Log.w(TAG, "console: ${msg.message().take(300)}")
                    }
                    return true
                }
            }
        }

        val dp = resources.displayMetrics.density
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.surface))
            setPadding((16 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            addView(TextView(context).apply {
                text = "Sign in to ${site.label} — Pak-man never sees your password"
                setTextColor(ContextCompat.getColor(context, R.color.textSecondary))
                textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(AppCompatButton(context).apply {
                text = "Done"
                isAllCaps = false
                setTextColor(ContextCompat.getColor(context, R.color.onAccent))
                setBackgroundResource(R.drawable.bg_btn_download)
                setPadding((18 * dp).toInt(), 0, (18 * dp).toInt(), (6 * dp).toInt())
                stateListAnimator = null
                setOnClickListener { if (!checkSignedIn()) finishSignedOut() }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, (44 * dp).toInt()))
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })
        if (savedInstanceState == null) web.loadUrl(site.loginUrl) else web.restoreState(savedInstanceState)
    }

    override fun onResume() {
        super.onResume()
        handler.post(poll)
    }

    override fun onPause() {
        handler.removeCallbacks(poll)
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    /** Finishes with a toast if the site's session cookie is present. */
    private fun checkSignedIn(): Boolean {
        if (isFinishing || !Accounts.isSignedIn(site)) return false
        CookieManager.getInstance().flush()
        Toast.makeText(this, "Signed in to ${site.label}", Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
        finish()
        return true
    }

    private fun finishSignedOut() {
        Toast.makeText(this, "Not signed in to ${site.label} yet", Toast.LENGTH_SHORT).show()
        finish()
    }

    @Deprecated("Back navigates inside the login flow first")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        web.destroy()
        super.onDestroy()
    }
}
