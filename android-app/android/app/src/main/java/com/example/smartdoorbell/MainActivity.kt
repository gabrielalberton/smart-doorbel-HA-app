package com.example.smartdoorbell

import android.Manifest
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import com.getcapacitor.BridgeActivity
import java.net.URLEncoder

class MainActivity : BridgeActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var promptedNotificationAccessThisSession = false
    private var promptedFullScreenThisSession = false
    private var promptedRemoteActivationThisSession = false
    private var setupDialog: AlertDialog? = null
    private var activityResumed = false
    private var launchingOwnActivity = false
    private var pipReceiver: BroadcastReceiver? = null
    private val backgroundMediaStopRunnable = Runnable { suspendWebMedia() }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        scheduleSpecialAccessCheck()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DoorbellNotifier.ensureChannels(this)
        ApkDownloadSupport.install(this, bridge.webView)
        DoorbellAudio.install(this, bridge.webView)
        bridge.webView.addJavascriptInterface(AppBridge(), APP_JS_INTERFACE)
        val configured = DoorbellConfig.initialize(this)
        if (!configured) {
            showPairingDialog()
        } else if (!handleOpenUrlIntent(intent)) {
            loadDoorbellUrl(DoorbellConfig.PUBLIC_BASE_URL + "/", "/")
        }
        if (configured) requestNotificationPermissionIfNeeded()
        pipReceiver = DoorbellPip.registerActions(this, { bridge?.webView }) { closeApp() }
    }

    override fun onStart() {
        super.onStart()
        mainHandler.removeCallbacks(backgroundMediaStopRunnable)
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        launchingOwnActivity = false
        DoorbellPip.update(this, autoEnter = DoorbellConfig.isConfigured())
        bridge?.webView?.evaluateJavascript("window.campainhaResumeMedia?.();", null)
        ApkDownloadSupport.resumePendingIfAllowed(this)
        if (DoorbellConfig.isConfigured()) scheduleSpecialAccessCheck()
    }

    // Media is not suspended here: entering PiP pauses the activity and the camera must keep playing.
    override fun onPause() {
        activityResumed = false
        // The device key cookie must reach disk even if the app is killed right after.
        CookieManager.getInstance().flush()
        super.onPause()
    }

    // Pure background (not PiP): the microphone and streams are switched off after one minute.
    override fun onStop() {
        mainHandler.removeCallbacks(backgroundMediaStopRunnable)
        if (!DoorbellPip.isActive(this)) {
            DoorbellAudio.release(this, bridge?.webView)
            mainHandler.postDelayed(backgroundMediaStopRunnable, BACKGROUND_MIC_TIMEOUT_MS)
        }
        super.onStop()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (DoorbellConfig.isConfigured() && !launchingOwnActivity && setupDialog?.isShowing != true) {
            DoorbellPip.enter(this)
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        DoorbellPip.notifyWebView(bridge?.webView, isInPictureInPictureMode)
        // PiP window dismissed (not expanded back): the activity is already stopped. Closing the
        // small window must close the app completely, not leave it running in the background.
        if (!isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            closeApp()
        }
    }

    // Settings screens and the APK installer opened by the app must not shrink it into PiP.
    @Deprecated("Deprecated in Java")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        launchingOwnActivity = true
        @Suppress("DEPRECATION")
        super.startActivityForResult(intent, requestCode, options)
    }

    override fun onDestroy() {
        pipReceiver?.let { runCatching { unregisterReceiver(it) } }
        pipReceiver = null
        DoorbellAudio.release(this, bridge?.webView)
        mainHandler.removeCallbacksAndMessages(null)
        setupDialog?.dismiss()
        setupDialog = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenUrlIntent(intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun showPairingDialog() {
        if (isFinishing || isDestroyed || setupDialog?.isShowing == true) return
        val padding = (20 * resources.displayMetrics.density).toInt()
        val defaultEndpoint = PairingConfig.defaultEndpoint
        // On Wi-Fi the build's default server is almost certainly the right one, so
        // the address is hidden behind a link instead of being asked every time.
        val hideEndpoint = defaultEndpoint.isNotBlank() && isOnWifi()
        val endpointInput = EditText(this).apply {
            hint = "https://campainha.exemplo.com"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(defaultEndpoint)
            visibility = if (hideEndpoint) View.GONE else View.VISIBLE
        }
        val changeServerLink = TextView(this).apply {
            text = "Servidor: ${DoorbellConfig.hostOf(defaultEndpoint).orEmpty()} · trocar"
            setPadding(0, padding / 2, 0, padding / 2)
            setTextColor(currentTextColorAccent())
            visibility = if (hideEndpoint) View.VISIBLE else View.GONE
            setOnClickListener {
                visibility = View.GONE
                endpointInput.visibility = View.VISIBLE
                endpointInput.requestFocus()
            }
        }
        val nameInput = EditText(this).apply {
            hint = "Seu nome (ex.: Gabriel)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setSingleLine(true)
        }
        val passwordInput = EditText(this).apply {
            hint = "Senha"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)
            for (view in listOf(changeServerLink, endpointInput, nameInput, passwordInput)) {
                addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        setupDialog = AlertDialog.Builder(this)
            .setTitle("Conectar à campainha")
            .setMessage(
                if (hideEndpoint) "Informe seu nome e a senha da campainha."
                else "Informe o endpoint HTTPS, seu nome e a senha configurada no servidor."
            )
            .setView(form)
            .setCancelable(false)
            .setPositiveButton("Conectar", null)
            .create()
        setupDialog?.setOnShowListener {
            setupDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { button ->
                val name = nameInput.text.toString().trim()
                if (name.isEmpty()) {
                    nameInput.error = "Informe seu nome"
                    nameInput.requestFocus()
                    return@setOnClickListener
                }
                button.isEnabled = false
                PairingConfig.pairAsync(endpointInput.text.toString(), passwordInput.text.toString(), name) { result ->
                    button.isEnabled = true
                    result.onSuccess { pairing ->
                        PairingConfig.save(this, pairing.config)
                        DoorbellConfig.apply(pairing.config)
                        passwordInput.text?.clear()
                        setupDialog?.dismiss()
                        setupDialog = null
                        requestNotificationPermissionIfNeeded()
                        val enrollment = pairing.enrollment
                        if (enrollment != null) {
                            Toast.makeText(this, "Campainha conectada. Acesso fora de casa ativado.", Toast.LENGTH_LONG).show()
                            postDeviceEnrollment(enrollment)
                        } else {
                            Toast.makeText(
                                this,
                                "Campainha conectada. Para abrir fora de casa sem login, ative em casa nas Configurações.",
                                Toast.LENGTH_LONG
                            ).show()
                            loadDoorbellUrl(DoorbellConfig.PUBLIC_BASE_URL + "/", "/")
                        }
                    }.onFailure { error ->
                        passwordInput.text?.clear()
                        passwordInput.requestFocus()
                        // A network failure may mean the default server is wrong; let the user see it.
                        if (endpointInput.visibility != View.VISIBLE && error !is SecurityException) {
                            changeServerLink.visibility = View.GONE
                            endpointInput.visibility = View.VISIBLE
                        }
                        Toast.makeText(this, error.message ?: "Falha no pareamento", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        setupDialog?.show()
    }

    /** Top-level POST so the server's device cookie lands in the WebView's cookie jar. */
    private fun postDeviceEnrollment(enrollment: DeviceEnrollment) {
        promptedRemoteActivationThisSession = true
        val next = DoorbellConfig.withAppVersion("/")
        val body = "code=${URLEncoder.encode(enrollment.code, "UTF-8")}&next=${URLEncoder.encode(next, "UTF-8")}"
        bridge?.webView?.post {
            bridge?.webView?.postUrl(enrollment.enrollUrl, body.toByteArray(Charsets.UTF_8))
        }
        // Persist the new cookie promptly instead of waiting for the WebView's periodic save.
        for (delay in listOf(3_000L, 10_000L)) {
            mainHandler.postDelayed({ CookieManager.getInstance().flush() }, delay)
        }
    }

    private fun isOnWifi(): Boolean {
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return false
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun currentTextColorAccent(): Int {
        val value = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.colorAccent, value, true)
        return value.data
    }

    private fun scheduleSpecialAccessCheck() {
        mainHandler.removeCallbacksAndMessages(SETUP_TOKEN)
        mainHandler.postAtTime({ promptNextMissingAccess() }, SETUP_TOKEN, android.os.SystemClock.uptimeMillis() + 500)
    }

    private fun promptNextMissingAccess() {
        if (!DoorbellConfig.isConfigured() || !activityResumed || isFinishing || isDestroyed || setupDialog?.isShowing == true) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        if (!isNotificationListenerEnabled() && !promptedNotificationAccessThisSession) {
            promptedNotificationAccessThisSession = true
            showAccessDialog(
                title = "Ativar chamadas da campainha",
                message = "Permita que o app Campainha veja apenas o gatilho discreto enviado pelo Home Assistant. Isso é necessário para abrir a chamada nativa.",
                positiveLabel = "Abrir acesso a notificações"
            ) {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
            return
        }

        // Android may switch "full screen notifications" off again when a sideloaded update is
        // installed. Ask again only if the user did not say "Agora não" recently, so an update
        // does not bring the same dialog back every time.
        val setupPrefs = getSharedPreferences(SETUP_PREFS, MODE_PRIVATE)
        val fullScreenAllowed = DoorbellNotifier.canUseFullScreenIntent(this)
        if (fullScreenAllowed) {
            setupPrefs.edit().putBoolean(PREF_FSI_WAS_GRANTED, true).remove(PREF_FSI_SNOOZE_UNTIL).apply()
        } else if (!promptedFullScreenThisSession &&
            System.currentTimeMillis() >= setupPrefs.getLong(PREF_FSI_SNOOZE_UNTIL, 0L)
        ) {
            promptedFullScreenThisSession = true
            val revokedByUpdate = setupPrefs.getBoolean(PREF_FSI_WAS_GRANTED, false)
            showAccessDialog(
                title = if (revokedByUpdate) "Tela cheia foi desligada" else "Permitir tela cheia",
                message = if (revokedByUpdate) {
                    "O Android desligou “Notificações em tela cheia” do Campainha (costuma acontecer ao atualizar o app). Sem isso, com o celular bloqueado a campainha só aparece como notificação."
                } else {
                    "Ative Campainha em “Notificações em tela cheia”. Assim, quando alguém tocar, a tela acende e a câmera aparece mesmo com o celular bloqueado."
                },
                positiveLabel = "Abrir configuração",
                negativeAction = {
                    setupPrefs.edit()
                        .putLong(PREF_FSI_SNOOZE_UNTIL, System.currentTimeMillis() + FSI_SNOOZE_MS)
                        .apply()
                }
            ) {
                DoorbellNotifier.fullScreenSettingsIntent(this)?.let { startActivity(it) }
            }
            return
        }

        // Without the device key the public address falls back to the Authelia login.
        // It can only be issued on the home network, so offer it there.
        if (!hasDeviceKeyCookie() && isOnWifi() && !promptedRemoteActivationThisSession) {
            promptedRemoteActivationThisSession = true
            showRemoteActivationDialog()
        }
    }

    private fun hasDeviceKeyCookie(): Boolean {
        val cookies = CookieManager.getInstance().getCookie(DoorbellConfig.PUBLIC_BASE_URL + "/") ?: return false
        return cookies.split(';').any { it.trim().startsWith("$DEVICE_KEY_COOKIE=") }
    }

    private fun showRemoteActivationDialog() {
        val config = PairingConfig.load(this) ?: return
        val padding = (20 * resources.displayMetrics.density).toInt()
        val nameInput = EditText(this).apply {
            hint = "Seu nome (ex.: Gabriel)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setSingleLine(true)
        }
        val passwordInput = EditText(this).apply {
            hint = "Senha da campainha"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)
            for (view in listOf(nameInput, passwordInput)) {
                addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        setupDialog = AlertDialog.Builder(this)
            .setTitle("Ativar acesso fora de casa")
            .setMessage("Este celular ainda não está liberado para abrir a campainha fora de casa sem o login. Informe seu nome e a senha da campainha (só funciona no Wi-Fi de casa).")
            .setView(form)
            .setNegativeButton("Agora não", null)
            .setPositiveButton("Ativar", null)
            .create()
        setupDialog?.setOnShowListener {
            setupDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { button ->
                val name = nameInput.text.toString().trim()
                if (name.isEmpty()) {
                    nameInput.error = "Informe seu nome"
                    nameInput.requestFocus()
                    return@setOnClickListener
                }
                button.isEnabled = false
                PairingConfig.enrollAsync(config, passwordInput.text.toString(), name) { result ->
                    button.isEnabled = true
                    passwordInput.text?.clear()
                    result.onSuccess { enrollment ->
                        setupDialog?.dismiss()
                        Toast.makeText(this, "Acesso fora de casa ativado.", Toast.LENGTH_LONG).show()
                        postDeviceEnrollment(enrollment)
                    }.onFailure { error ->
                        passwordInput.requestFocus()
                        Toast.makeText(this, error.message ?: "Falha ao ativar", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        setupDialog?.setOnDismissListener {
            setupDialog = null
            scheduleSpecialAccessCheck()
        }
        setupDialog?.show()
    }

    private fun showAccessDialog(
        title: String,
        message: String,
        positiveLabel: String,
        negativeAction: () -> Unit = {},
        positiveAction: () -> Unit
    ) {
        setupDialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("Agora não") { _, _ -> runCatching { negativeAction() } }
            .setPositiveButton(positiveLabel) { _, _ ->
                runCatching { positiveAction() }
            }
            .create()
        setupDialog?.setOnDismissListener {
            setupDialog = null
            scheduleSpecialAccessCheck()
        }
        setupDialog?.show()
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return enabled.contains(packageName, ignoreCase = true)
    }

    private fun handleOpenUrlIntent(intent: Intent?): Boolean {
        val openUrl = resolveOpenUrl(intent) ?: return false
        DoorbellNotifier.cancelIncomingCall(this)
        loadDoorbellUrl(openUrl, if (openUrl.contains("/atender")) "/atender" else "/")
        return true
    }

    private fun loadDoorbellUrl(preferredUrl: String, defaultPath: String) {
        DoorbellUrlChooser.chooseAsync(preferredUrl, defaultPath) { chosenUrl ->
            bridge?.webView?.post {
                bridge?.webView?.loadUrl(DoorbellConfig.withAppVersion(chosenUrl))
            }
        }
    }

    /** window.CampainhaApp: lets the page's close button really close the app (no PiP). */
    private inner class AppBridge {
        @JavascriptInterface
        fun close() {
            mainHandler.post { closeApp() }
        }
    }

    private fun closeApp() {
        if (isFinishing || isDestroyed) return
        DoorbellPip.update(this, autoEnter = false)
        suspendWebMedia()
        DoorbellAudio.release(this, bridge?.webView)
        CookieManager.getInstance().flush()
        finishAndRemoveTask()
    }

    private fun suspendWebMedia() {
        bridge?.webView?.evaluateJavascript("window.campainhaSuspendMedia?.();", null)
    }

    private fun resolveOpenUrl(intent: Intent?): String? {
        intent ?: return null
        intent.getStringExtra(DoorbellConfig.EXTRA_OPEN_URL)?.let { return it }
        val data = intent.data ?: return null
        if (data.scheme == BuildConfig.DEEP_LINK_SCHEME) {
            data.getQueryParameter("url")?.let { return it }
            return when {
                data.host == "atender" || data.path == "/atender" -> DoorbellConfig.DEFAULT_ATTEND_URL
                data.host == "open" -> DoorbellConfig.PUBLIC_BASE_URL + "/"
                else -> DoorbellConfig.PUBLIC_BASE_URL + "/"
            }
        }
        if (data.scheme == "https" && DoorbellConfig.isDoorbellHost(data.host)) {
            return data.toString()
        }
        return null
    }

    companion object {
        private val SETUP_TOKEN = Any()
        private const val DEVICE_KEY_COOKIE = "doorbell_device"
        private const val APP_JS_INTERFACE = "CampainhaApp"
        private const val BACKGROUND_MIC_TIMEOUT_MS = 60_000L
        private const val SETUP_PREFS = "campainha_setup"
        private const val PREF_FSI_WAS_GRANTED = "fsi_was_granted"
        private const val PREF_FSI_SNOOZE_UNTIL = "fsi_snooze_until"
        private const val FSI_SNOOZE_MS = 30L * 24 * 60 * 60 * 1000
    }
}
