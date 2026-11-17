package com.chiking.jdownloader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var urlInput: EditText
    private lateinit var downloadButton: Button
    private lateinit var chomper: ChomperView
    private lateinit var statusText: TextView
    private lateinit var videoTitle: TextView
    private lateinit var facebookState: TextView
    private lateinit var facebookButton: Button
    private lateinit var instagramState: TextView
    private lateinit var instagramButton: Button
    private lateinit var redditState: TextView
    private lateinit var redditButton: Button

    /** True while a link is being resolved, before the download service takes over. */
    private var resolving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlInput = findViewById(R.id.urlInput)
        downloadButton = findViewById(R.id.downloadButton)
        chomper = findViewById(R.id.chomper)
        statusText = findViewById(R.id.statusText)
        videoTitle = findViewById(R.id.videoTitle)
        facebookState = findViewById(R.id.facebookState)
        facebookButton = findViewById(R.id.facebookButton)
        instagramState = findViewById(R.id.instagramState)
        instagramButton = findViewById(R.id.instagramButton)
        redditState = findViewById(R.id.redditState)
        redditButton = findViewById(R.id.redditButton)

        findViewById<Button>(R.id.pasteButton).setOnClickListener {
            val clipboard = getSystemService(android.content.ClipboardManager::class.java)
            val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (!text.isNullOrBlank()) urlInput.setText(text.trim())
        }
        findViewById<Button>(R.id.clearButton).setOnClickListener {
            urlInput.text?.clear()
            urlInput.requestFocus()
            if (!resolving && DownloadService.state.value !is DownloadState.Active) {
                setStatus("")
                videoTitle.visibility = View.GONE
                chomper.visibility = View.GONE
            }
        }
        downloadButton.setOnClickListener { startResolve() }
        facebookButton.setOnClickListener { toggleAccount(Accounts.Site.FACEBOOK) }
        instagramButton.setOnClickListener { toggleAccount(Accounts.Site.INSTAGRAM) }
        redditButton.setOnClickListener { toggleAccount(Accounts.Site.REDDIT) }

        // The chomper follows the download service's live progress.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadService.state.collect { render(it) }
            }
        }

        requestDownloadPermissions()
        handleShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshAccounts() // picks up a sign-in that just finished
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

    private fun extractUrl(text: String): String? = Regex("https?://\\S+").find(text)?.value

    /**
     * Progress lives in a notification as well as on the chomper, and on API 28
     * and below files go straight to the public Downloads folder, so both need
     * asking for up front.
     */
    private fun requestDownloadPermissions() {
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) wanted += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) wanted += Manifest.permission.WRITE_EXTERNAL_STORAGE
        val missing = wanted.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1)
    }

    private fun startResolve() {
        val url = extractUrl(urlInput.text?.toString()?.trim().orEmpty())
        if (url == null) {
            setStatus("Paste a video link first.", error = true)
            return
        }
        val site = Site.of(url)
        if (site == null) {
            setStatus("Pak-man eats TikTok, Facebook, Instagram, YouTube, Reddit and Snapchat links.", error = true)
            return
        }

        resolving = true
        downloadButton.isEnabled = false
        videoTitle.visibility = View.GONE
        chomper.reset()
        chomper.visibility = View.VISIBLE
        setStatus("Finding the ${site.label} video…")

        lifecycleScope.launch {
            try {
                val media = withContext(Dispatchers.IO) { Resolvers.resolve(url) }
                DownloadService.start(this@MainActivity, media)
                showTitle(media.title)
            } catch (e: NeedsSignIn) {
                chomper.visibility = View.GONE
                setStatus("Couldn't get the video: ${e.message}", error = true)
            } catch (e: Exception) {
                chomper.visibility = View.GONE
                setStatus("Couldn't get the video: ${e.message ?: "unknown error"}", error = true)
            } finally {
                resolving = false
                downloadButton.isEnabled = true
            }
        }
    }

    private fun render(state: DownloadState) {
        when (state) {
            is DownloadState.Idle -> Unit
            is DownloadState.Active -> {
                chomper.visibility = View.VISIBLE
                chomper.setProgress(if (state.percent >= 0) state.percent / 100f else -1f)
                setStatus(state.note)
                showTitle(state.title)
            }
            is DownloadState.Done -> {
                chomper.visibility = View.VISIBLE
                chomper.setProgress(1f)
                setStatus("CHOMPED! Saved to ${state.where}", success = true)
            }
            is DownloadState.Failed -> {
                if (resolving) return
                chomper.visibility = View.GONE
                setStatus(state.message, error = true)
            }
        }
    }

    private fun toggleAccount(site: Accounts.Site) {
        if (Accounts.isSignedIn(site)) {
            Accounts.signOut(site) { runOnUiThread { refreshAccounts() } }
        } else {
            startActivity(LoginActivity.intent(this, site))
        }
    }

    private fun refreshAccounts() {
        fun show(site: Accounts.Site, state: TextView, button: Button) {
            val signedIn = Accounts.isSignedIn(site)
            state.text = if (signedIn) "${site.label}  ● signed in" else "${site.label}  ○ signed out"
            state.setTextColor(ContextCompat.getColor(this, if (signedIn) R.color.success else R.color.textSecondary))
            button.text = if (signedIn) "Sign out" else "Sign in"
        }
        show(Accounts.Site.FACEBOOK, facebookState, facebookButton)
        show(Accounts.Site.INSTAGRAM, instagramState, instagramButton)
        show(Accounts.Site.REDDIT, redditState, redditButton)
    }

    private fun showTitle(title: String) {
        if (title.isBlank()) return
        videoTitle.text = title
        videoTitle.visibility = View.VISIBLE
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
