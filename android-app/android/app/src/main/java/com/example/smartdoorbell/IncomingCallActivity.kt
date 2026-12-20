package com.example.smartdoorbell

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle

class IncomingCallActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var statusView: TextView
    private lateinit var previewContainer: FrameLayout
    private lateinit var actionsZone: FrameLayout
    private var alreadyTriedFallback = false
    private var terminalLoadError = false
    private val timeoutHandler = Handler(Looper.getMainLooper())
    private val timeoutRunnable = Runnable {
        DoorbellNotifier.cancelIncomingCall(this)
        if (!isFinishing) finish()
    }
    private val answeredSessionRunnable = Runnable {
        if (!isFinishing) finish()
    }
    private var answered = false
    // The doorbell page finished loading in this WebView (answering can switch it in place).
    private var pageReady = false
    // /api/attend (or /atender, which notifies by itself) was already sent for this call.
    private var attendSent = false
    private var pipReceiver: BroadcastReceiver? = null
    private val backgroundMediaStopRunnable = Runnable { suspendWebMedia() }

    private val answerUrl: String
        get() = intent.getStringExtra(DoorbellConfig.EXTRA_OPEN_URL) ?: DoorbellConfig.DEFAULT_ATTEND_URL

    private val previewUrl: String
        get() = intent.getStringExtra(DoorbellConfig.EXTRA_PREVIEW_URL)
            ?: DoorbellConfig.previewUrlFromAnswer(answerUrl)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!DoorbellConfig.initialize(this)) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        showOverLockScreen()
        buildLayout()
        DoorbellUrlChooser.chooseAsync(previewUrl, "/?native_call=1") { url ->
            if (isFinishing || isDestroyed) return@chooseAsync
            showStatus(if (url.contains(".local.")) "Conectando pela rede local…" else "Conectando pela nuvem…")
            webView.loadUrl(url)
        }
        timeoutHandler.postDelayed(timeoutRunnable, DoorbellNotifier.CALL_TIMEOUT_MS)
        pipReceiver = DoorbellPip.registerActions(this, { if (::webView.isInitialized) webView else null }) {
            DoorbellNotifier.cancelIncomingCall(this)
            if (!isFinishing) finishAndRemoveTask()
        }
        DoorbellPip.update(this, autoEnter = false)
        if (intent.action == DoorbellConfig.ACTION_ANSWER) answer()
    }

    // singleTop: "Atender" in the notification reaches the call screen that is already open.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == DoorbellConfig.ACTION_ANSWER) answer()
    }

    override fun onStart() {
        super.onStart()
        timeoutHandler.removeCallbacks(backgroundMediaStopRunnable)
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) {
            webView.onResume()
            webView.evaluateJavascript("window.campainhaResumeMedia?.();", null)
        }
        ApkDownloadSupport.resumePendingIfAllowed(this)
    }

    // No onPause handling: entering PiP pauses the activity and the camera must keep playing.
    // Pure background (not PiP): the microphone and streams are switched off after one minute.
    override fun onStop() {
        CookieManager.getInstance().flush()
        timeoutHandler.removeCallbacks(backgroundMediaStopRunnable)
        if (!DoorbellPip.isActive(this)) {
            if (::webView.isInitialized) {
                DoorbellAudio.release(this, webView)
                webView.onPause()
            }
            timeoutHandler.postDelayed(backgroundMediaStopRunnable, BACKGROUND_MIC_TIMEOUT_MS)
        }
        super.onStop()
    }

    // PiP only after Atender, so the silent preview never exposes the mic action.
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (answered) DoorbellPip.enter(this)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (::statusView.isInitialized && isInPictureInPictureMode) statusView.visibility = View.GONE
        if (::webView.isInitialized) DoorbellPip.notifyWebView(webView, isInPictureInPictureMode)
        // PiP window closed by the user ends the call session; onDestroy suspends the media.
        if (!isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            if (!isFinishing) finishAndRemoveTask()
        }
    }

    override fun onDestroy() {
        pipReceiver?.let { runCatching { unregisterReceiver(it) } }
        pipReceiver = null
        timeoutHandler.removeCallbacksAndMessages(null)
        runCatching {
            DoorbellAudio.release(this, webView)
            suspendWebMedia()
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }

    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_ALLOW_LOCK_WHILE_SCREEN_ON
        )
    }

    private fun buildLayout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    pageReady = false
                    terminalLoadError = false
                    showStatus("Carregando câmeras…")
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (url != null && DoorbellConfig.isDoorbellHost(Uri.parse(url).host)) {
                        pageReady = true
                        // Answered while the page was still loading: switch it to the call now.
                        if (answered) applyAnswerToPage()
                    }
                    if (!terminalLoadError) statusView.visibility = View.GONE
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: WebResourceResponse
                ) {
                    if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                        tryFallback(view, request.url.toString())
                    }
                }

                @Suppress("DEPRECATION")
                override fun onReceivedError(
                    view: WebView,
                    errorCode: Int,
                    description: String?,
                    failingUrl: String?
                ) {
                    if (failingUrl != null) tryFallback(view, failingUrl)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    val needsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    val needsVideo = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                    val audioGranted = ContextCompat.checkSelfPermission(
                        this@IncomingCallActivity,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    val cameraGranted = ContextCompat.checkSelfPermission(
                        this@IncomingCallActivity,
                        Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED
                    if ((!needsAudio || audioGranted) && (!needsVideo || cameraGranted)) {
                        request.grant(request.resources)
                    } else {
                        request.deny()
                    }
                }
            }
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            }
            CookieManager.getInstance().setAcceptCookie(true)
        }
        ApkDownloadSupport.install(this, webView)
        DoorbellAudio.install(this, webView)

        statusView = TextView(this).apply {
            text = "Preparando câmeras…"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(Color.rgb(3, 7, 18))
        }

        previewContainer = FrameLayout(this).apply {
            addView(
                webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                statusView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
        }

        val decline = callButton("Recusar", Color.rgb(211, 47, 47)) { decline() }
        val answer = callButton("Atender", Color.rgb(20, 150, 75)) { answer() }
        val buttonParams = LinearLayout.LayoutParams(0, dp(72), 1f).apply {
            setMargins(dp(8), 0, dp(8), 0)
        }
        actionsRow.addView(decline, buttonParams)
        actionsRow.addView(answer, buttonParams)

        actionsZone = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(3, 7, 18))
            addView(
                actionsRow,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
        }

        root.addView(
            previewContainer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, previewHeightPx())
        )
        root.addView(
            actionsZone,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(root)
    }

    private fun callButton(label: String, color: Int, action: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 19f
            setTextColor(Color.WHITE)
            isAllCaps = false
            gravity = Gravity.CENTER
            minHeight = 0
            minimumHeight = 0
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(color)
                cornerRadius = dp(36).toFloat()
            }
            contentDescription = label
            setOnClickListener { action() }
        }
    }

    private fun answer() {
        if (answered) return
        answered = true
        DoorbellNotifier.cancelIncomingCall(this)
        timeoutHandler.removeCallbacks(timeoutRunnable)
        actionsZone.visibility = View.GONE
        previewContainer.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        )
        showStatus("Atendendo…")

        val currentHost = runCatching { Uri.parse(webView.url).host }.getOrNull()
        if (pageReady && DoorbellConfig.isDoorbellHost(currentHost)) {
            applyAnswerToPage()
        } else if (terminalLoadError) {
            // The preview never loaded: open the answer page instead. app_version keeps the
            // page in app mode (otherwise it offers the APK download as if in a browser).
            attendSent = true
            DoorbellUrlChooser.chooseAsync(answerUrl, "/atender") { chosenAnswerUrl ->
                if (isFinishing || isDestroyed) return@chooseAsync
                webView.loadUrl(DoorbellConfig.withAppVersion(chosenAnswerUrl))
            }
        }
        // Otherwise the preview is still loading; onPageFinished applies the answer.
        timeoutHandler.postDelayed(answeredSessionRunnable, ANSWERED_SESSION_TIMEOUT_MS)
        DoorbellPip.update(this, autoEnter = true)
    }

    /** Turns the silent preview page into the answered call, in place (same streams). */
    private fun applyAnswerToPage() {
        val notifyAttend = if (attendSent) "" else """
            fetch('/api/attend', {
                method: 'POST',
                credentials: 'include',
                headers: {'content-type': 'application/json'},
                body: '{}'
            }).catch(() => {});
        """.trimIndent()
        attendSent = true
        webView.evaluateJavascript(
            """
            $notifyAttend
            document.body.classList.remove('native-call');
            document.body.style.overflow = '';
            window.campainhaAnswerCall?.();
            window.scrollTo(0, 0);
            """.trimIndent(),
            null
        )
        statusView.visibility = View.GONE
    }

    private fun decline() {
        timeoutHandler.removeCallbacks(timeoutRunnable)
        DoorbellNotifier.cancelIncomingCall(this)
        finish()
    }

    private fun tryFallback(view: WebView, failedUrl: String) {
        if (alreadyTriedFallback) {
            terminalLoadError = true
            showStatus("Não foi possível carregar as câmeras. Verifique a rede e tente novamente.")
            return
        }
        val fallback = DoorbellUrlChooser.alternateForFailedUrl(failedUrl)
        if (fallback == null) {
            terminalLoadError = true
            showStatus("Não foi possível carregar as câmeras.")
            return
        }
        alreadyTriedFallback = true
        showStatus("Tentando outra rota…")
        view.post { view.loadUrl(fallback) }
    }

    private fun showStatus(message: String) {
        if (!::statusView.isInitialized) return
        statusView.text = message
        statusView.visibility = View.VISIBLE
    }

    private fun suspendWebMedia() {
        if (!::webView.isInitialized) return
        webView.evaluateJavascript("window.campainhaSuspendMedia?.();", null)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun previewHeightPx(): Int {
        val metrics = resources.displayMetrics
        // Must match the web call layout: #stage is 10:9 and #secondaryStage 40:27
        // (both stretched +20%), each with a 4px bottom margin.
        val twoCameraHeight = (metrics.widthPixels * (9f / 10f + 27f / 40f)).toInt() + dp(8)
        // The answer/decline buttons only need their own height plus some room.
        val maxHeight = metrics.heightPixels - dp(MIN_ACTIONS_ZONE_DP)
        return minOf(twoCameraHeight, maxHeight)
    }

    companion object {
        private const val ANSWERED_SESSION_TIMEOUT_MS = 5 * 60 * 1000L
        private const val MIN_ACTIONS_ZONE_DP = 150
        private const val BACKGROUND_MIC_TIMEOUT_MS = 60_000L
    }
}
