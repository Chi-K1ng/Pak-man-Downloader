package com.chiking.jdownloader

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * Shows Facebook's or Instagram's own login page. The password is typed into
 * their page, never into Pak-man; all the app keeps is the session cookie the
 * site sets afterwards, which stays in this app's private WebView storage and is
 * only sent back to that same site (see [Accounts] and [Http]).
 */
class LoginActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_SITE = "site"

        fun intent(context: Context, site: Accounts.Site): Intent =
            Intent(context, LoginActivity::class.java).putExtra(EXTRA_SITE, site.name)
    }

    private lateinit var site: Accounts.Site
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        site = Accounts.Site.valueOf(intent.getStringExtra(EXTRA_SITE) ?: Accounts.Site.FACEBOOK.name)
        title = "Sign in to ${site.label}"

        CookieManager.getInstance().setAcceptCookie(true)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true // both login pages need it
            settings.domStorageEnabled = true
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) = checkSignedIn()
                override fun onPageFinished(view: WebView, url: String) = checkSignedIn()
            }
        }
        setContentView(web)
        if (savedInstanceState == null) web.loadUrl(site.loginUrl) else web.restoreState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    private fun checkSignedIn() {
        if (isFinishing || !Accounts.isSignedIn(site)) return
        CookieManager.getInstance().flush()
        Toast.makeText(this, "Signed in to ${site.label}", Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
        finish()
    }

    @Deprecated("Back navigates inside the login flow first")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }
}
