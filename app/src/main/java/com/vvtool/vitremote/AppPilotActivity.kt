package com.vvtool.vitremote

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

/** Full-screen, chrome-free website surface for AppPilot Feature 1. */
class AppPilotActivity : Activity() {
    companion object {
        const val EXTRA_FEATURE7_URL = "feature7_url"
        const val EXTRA_FEATURE7_TASK_ID = "feature7_task_id"
        @Volatile var isFeature1Visible: Boolean = false
            private set
        @Volatile private var current: AppPilotActivity? = null
        fun closeForProtectedKeyword() {
            val activity = current ?: return
            activity.runOnUiThread {
                if (!activity.isFinishing) {
                    android.widget.Toast.makeText(activity, "Feature 1 closed: a protected website keyword was detected.", android.widget.Toast.LENGTH_LONG).show()
                    val selectedPackage = AppPilotPrefs.detectionTarget(activity)
                    val selectedLaunch = selectedPackage
                        .takeIf { it.isNotBlank() && it != activity.packageName }
                        ?.let { activity.packageManager.getLaunchIntentForPackage(it) }
                    if (selectedLaunch != null) {
                        selectedLaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                        activity.startActivity(selectedLaunch)
                    } else {
                        activity.startActivity(
                            Intent(activity, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        )
                    }
                    activity.finish()
                }
            }
        }
    }
    private lateinit var web: WebView
    private lateinit var progress: ProgressBar
    private lateinit var errorPanel: TextView
    private lateinit var root: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private val handler = Handler(Looper.getMainLooper())
    private var loadTimedOut = false
    private var lastMainFrameUrl: String? = null
    private var http503RetryCount = 0
    private var feature7TaskId: String? = null
    private var isMainHome: Boolean = false

    private val loadTimeout = Runnable {
        if (::web.isInitialized && web.progress < 100) {
            loadTimedOut = true
            progress.visibility = View.GONE
            showError("This website is taking too long to respond. Check the connection and tap to retry.")
        }
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveMode() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
    }

    private fun showLoading() {
        loadTimedOut = false
        handler.removeCallbacks(loadTimeout)
        handler.postDelayed(loadTimeout, 15_000L)
        progress.visibility = View.VISIBLE
        progress.progress = 0
        errorPanel.visibility = View.GONE
    }

    private fun finishLoading() {
        handler.removeCallbacks(loadTimeout)
        loadTimedOut = false
        progress.progress = 100
        progress.visibility = View.GONE
        if (::errorPanel.isInitialized) {
            errorPanel.visibility = View.GONE
        }
    }

    private fun showError(message: String) {
        errorPanel.text = "$message\n\nTap here to retry"
        errorPanel.visibility = View.VISIBLE
        errorPanel.setOnClickListener {
            errorPanel.visibility = View.GONE
            if (::web.isInitialized) web.reload()
        }
    }

    private fun openExternal(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "No app can open this link",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyImmersiveMode()

        feature7TaskId = intent.getStringExtra(EXTRA_FEATURE7_TASK_ID)
        isMainHome = intent.getBooleanExtra(MainActivity.EXTRA_MAIN_HOME, false)
        val targetPackage = AppPilotPrefs.detectionTarget(this)
        val startUrl = intent.getStringExtra(EXTRA_FEATURE7_URL)
            ?: intent.getStringExtra(MainActivity.EXTRA_MAIN_HOME_URL)
            ?: AppPilotWebsiteConfig.websiteFor(this, targetPackage)
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            isFocusableInTouchMode = true

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                loadsImagesAutomatically = true
                javaScriptCanOpenWindowsAutomatically = true
                setSupportMultipleWindows(true)
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                loadWithOverviewMode = false
                useWideViewPort = true
                cacheMode = WebSettings.LOAD_DEFAULT
                defaultTextEncodingName = "UTF-8"
                allowFileAccess = false
                allowContentAccess = false

                if (android.os.Build.VERSION.SDK_INT >= 21) {
                    mixedContentMode =
                        WebSettings.MIXED_CONTENT_NEVER_ALLOW
                }
            }

            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance()
                .setAcceptThirdPartyCookies(this, true)

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(
                    view: WebView?,
                    url: String?,
                    favicon: android.graphics.Bitmap?
                ) {
                    val currentUrl = url.orEmpty()
                    if (currentUrl != lastMainFrameUrl) {
                        lastMainFrameUrl = currentUrl
                        http503RetryCount = 0
                    }
                    showLoading()
                }

                override fun onPageFinished(
                    view: WebView?,
                    url: String?
                ) {
                    finishLoading()
                    feature7TaskId?.let { Feature7TaskEngine.reportActivityResult(this@AppPilotActivity, it, "LOADED", "Main page finished loading") }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase().orEmpty()

                    return when (scheme) {
                        "http", "https" -> false
                        "about", "blob", "data" -> false
                        else -> {
                            openExternal(uri)
                            true
                        }
                    }
                }

                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    url: String?
                ): Boolean {
                    if (url.isNullOrBlank()) return false

                    val uri = Uri.parse(url)

                    return when (uri.scheme?.lowercase()) {
                        "http", "https", "about", "blob", "data" -> false
                        else -> {
                            openExternal(uri)
                            true
                        }
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        finishLoading()
                        val message = "Unable to load page: ${error?.description ?: "network error"}"
                        showError(message)
                        feature7TaskId?.let { Feature7TaskEngine.reportActivityResult(this@AppPilotActivity, it, "FAILED", message) }
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: android.webkit.WebResourceResponse?
                ) {
                    if (request?.isForMainFrame == true) {
                        val status = errorResponse?.statusCode ?: -1
                        if (status == 503 && http503RetryCount < 3 && view != null) {
                            // Three automatic retries absorb transient host overload.
                            http503RetryCount++
                            handler.postDelayed({ view.reload() }, 1200L)
                            return
                        }
                        finishLoading()
                        val message = "Website returned HTTP $status"
                        showError("$message. This response came from the website server, not vitRemote. Tap to retry when the site is available.")
                        feature7TaskId?.let { Feature7TaskEngine.reportActivityResult(this@AppPilotActivity, it, "FAILED", message) }
                    }
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: android.webkit.SslErrorHandler?,
                    error: android.net.http.SslError?
                ) {
                    handler?.cancel()
                    finishLoading()
                    val message = "Secure connection failed; certificate was not trusted"
                    showError("$message. This page was blocked for your safety.")
                    feature7TaskId?.let { Feature7TaskEngine.reportActivityResult(this@AppPilotActivity, it, "FAILED", message) }
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(
                    view: WebView?,
                    newProgress: Int
                ) {
                    // Explicitly reference the Activity property.
                    this@AppPilotActivity.progress.progress = newProgress

                    if (newProgress >= 100) {
                        finishLoading()
                    }
                }

                override fun onJsAlert(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    android.app.AlertDialog.Builder(this@AppPilotActivity)
                        .setMessage(message.orEmpty())
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            result?.confirm()
                        }
                        .setOnCancelListener {
                            result?.cancel()
                        }
                        .show()

                    return true
                }

                override fun onJsConfirm(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    android.app.AlertDialog.Builder(this@AppPilotActivity)
                        .setMessage(message.orEmpty())
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            result?.confirm()
                        }
                        .setNegativeButton(android.R.string.cancel) { _, _ ->
                            result?.cancel()
                        }
                        .setOnCancelListener {
                            result?.cancel()
                        }
                        .show()

                    return true
                }

                override fun onShowCustomView(
                    view: View?,
                    callback: CustomViewCallback?
                ) {
                    if (view == null) {
                        callback?.onCustomViewHidden()
                        return
                    }

                    if (customView != null) {
                        callback?.onCustomViewHidden()
                        return
                    }

                    customView = view
                    customViewCallback = callback

                    root.addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )

                    applyImmersiveMode()
                }

                override fun onHideCustomView() {
                    customView?.let {
                        root.removeView(it)
                    }

                    customView = null
                    customViewCallback?.onCustomViewHidden()
                    customViewCallback = null

                    applyImmersiveMode()
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: android.os.Message?
                ): Boolean {
                    val message = resultMsg ?: return false
                    val transport =
                        message.obj as? WebView.WebViewTransport ?: return false

                    val popup = WebView(this@AppPilotActivity)
                    popup.settings.javaScriptEnabled = true
                    popup.settings.domStorageEnabled = true

                    popup.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(
                            popupView: WebView?,
                            url: String?,
                            favicon: android.graphics.Bitmap?
                        ) {
                            if (!url.isNullOrBlank() && url != "about:blank") {
                                web.loadUrl(url)

                                popupView?.let { popupWindow ->
                                    popupWindow.post {
                                        popupWindow.stopLoading()
                                        popupWindow.destroy()
                                    }
                                }
                            }
                        }
                    }

                    transport.webView = popup
                    message.sendToTarget()
                    return true
                }
            }
        }

        progress = ProgressBar(
            this,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            isIndeterminate = false
            visibility = View.GONE
            progressTintList =
                android.content.res.ColorStateList.valueOf(
                    0xff36a3ff.toInt()
                )
        }

        errorPanel = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xff182331.toInt())
            setPadding(32, 32, 32, 32)
            visibility = View.GONE
            isClickable = true
        }

        root.addView(
            web,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        root.addView(
            progress,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                5,
                Gravity.TOP
            )
        )

        root.addView(
            errorPanel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        setContentView(root)

        if (savedInstanceState != null &&
            web.restoreState(savedInstanceState) != null
        ) {
            // Restored page and history; do not reload the configured URL.
        } else {
            web.loadUrl(startUrl)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val url = intent.getStringExtra(EXTRA_FEATURE7_URL)
            ?: intent.getStringExtra(MainActivity.EXTRA_MAIN_HOME_URL)
            ?: return
        feature7TaskId = intent.getStringExtra(EXTRA_FEATURE7_TASK_ID)
        isMainHome = intent.getBooleanExtra(MainActivity.EXTRA_MAIN_HOME, false)
        if (::web.isInitialized && (url.startsWith("https://") || url.startsWith("http://"))) {
            showLoading()
            web.loadUrl(url)
        }
    }

    override fun onResume() {
        super.onResume()
        current = this
        // Feature 7 and the launcher home WebView are not Feature 1 app-detection sessions.
        isFeature1Visible = feature7TaskId == null && !isMainHome
        applyImmersiveMode()
    }

    override fun onPause() {
        isFeature1Visible = false
        if (current === this) current = null
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)

        if (hasFocus) {
            applyImmersiveMode()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (customView != null) {
            (web.webChromeClient as? WebChromeClient)
                ?.onHideCustomView()
        } else if (::web.isInitialized && web.canGoBack()) {
            web.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::web.isInitialized) {
            web.saveState(outState)
        }

        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        isFeature1Visible = false
        if (current === this) current = null
        handler.removeCallbacksAndMessages(null)

        if (::web.isInitialized) {
            (web.parent as? ViewGroup)?.removeView(web)
            web.stopLoading()
            web.webChromeClient = null
            web.webViewClient = WebViewClient()
            web.destroy()
        }

        super.onDestroy()
    }
}