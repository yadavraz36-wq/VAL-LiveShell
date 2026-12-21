package com.`val`.liveshell

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class MainActivity : Activity() {

    companion object {
        private const val REQ_SCREEN_CAPTURE = 2001
        private const val REQ_FILE_CHOOSER = 2002
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var webView: WebView
    private lateinit var agentLayer: FrameLayout
    private lateinit var brain: LocalBrainManager
    private lateinit var db: VALDatabase
    private lateinit var wsManager: VALWebSocketManager
    private lateinit var voiceEngine: VALVoiceEngine
    private lateinit var radarEngine: VALRadarEngine
    private lateinit var screenVision: VALScreenVision
    private lateinit var alarmScheduler: VALAlarmScheduler
    private lateinit var overlayManager: VALOverlayManager
    private lateinit var sensorEngine: VALSensorEngine
    private lateinit var bridge: VALBridge

    private lateinit var drawerLayout: LinearLayout
    private lateinit var codeEditor: EditText
    private lateinit var consoleText: TextView
    private lateinit var fabBtn: TextView

    private val agentTabs = ConcurrentHashMap<String, WebView>()
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var lastSharedJson: String = "{}"
    private var bootWatchdogRunnable: Runnable? = null
    private var bootPending = false
    private var bootFatalErrors = 0

    private val defaultHtml = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>VAL OS Microkernel v3.4</title>
<style>
  html,body{margin:0;padding:0;width:100%;height:100%;background:#04070d;color:#d6f0ff;font-family:monospace;display:flex;align-items:center;justify-content:center;flex-direction:column;text-align:center;}
  h1{color:#00e5ff;letter-spacing:3px;margin:0 0 10px;}
  p{opacity:.75;max-width:540px;line-height:1.5;padding:0 16px;}
  .badge{margin-top:16px;padding:10px 16px;border:1px solid #00e5ff55;border-radius:8px;background:#0a1628;font-size:13px;}
</style>
</head>
<body>
  <h1>VAL OS v3.4 LOCKED</h1>
  <p>All native microkernel engines, static server :8001, overlay, notification brain, alarms, sensors &amp; file picker ready. Tap <b>&lt;/&gt;</b> at top-right to paste your VAL HTML and hit <b>APPLY</b>.</p>
  <div class="badge" id="st">Checking native bridge...</div>
  <script>
    try {
      VAL.notifyBootOk();
      const s = JSON.parse(VAL.getSystemStats());
      document.getElementById('st').textContent =
        'RAM Free: ' + s.freeRamMb + ' MB | Bat: ' + s.battery + '% (' + s.batteryTempC + 'C) | Service: ' + (s.coreService ? 'ON' : 'INIT');
    } catch(e) {
      document.getElementById('st').textContent = 'Bridge error: ' + e.message;
    }
  </script>
</body>
</html>
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashLogger()

        try {
            runCatching { captureShareIntent(intent) }

            brain = LocalBrainManager(this)
            db = VALDatabase(this)
            wsManager = VALWebSocketManager { ev, payload -> dispatchEvent(ev, payload) }
            voiceEngine = VALVoiceEngine(this) { ev, payload -> dispatchEvent(ev, payload) }
            radarEngine = VALRadarEngine { ev, payload -> dispatchEvent(ev, payload) }
            screenVision = VALScreenVision(this)
            alarmScheduler = VALAlarmScheduler(this)
            overlayManager = VALOverlayManager(this) { ev, payload -> dispatchEvent(ev, payload) }
            sensorEngine = VALSensorEngine(this) { ev, payload -> dispatchEvent(ev, payload) }

            VALNotificationService.onNotificationEvent = { ev, payload -> dispatchEvent(ev, payload) }
            VALAlarmReceiver.onAlarmFired = { payload -> dispatchEvent("val:alarm", payload) }

            VALCoreService.onFreezeCallback = {
                runCatching { brain.unloadModel() }
                runCatching { wsManager.closeAll() }
                runCatching { voiceEngine.shutdown() }
                runCatching { radarEngine.stopUdpListener() }
                runCatching { screenVision.release() }
                runCatching { sensorEngine.stopAll() }
                runCatching { overlayManager.hide() }
                mainHandler.post { closeAllAgentTabs() }
                dispatchEvent("val:safe_freeze", """{"status":"frozen"}""")
            }

            val root = FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
            }

            // 1. Primary Hardware-Accelerated WebView
            webView = WebView(this).apply {
                setBackgroundColor(Color.BLACK)
                setLayerType(View.LAYER_TYPE_HARDWARE, null)
                configureWebSettings(settings)
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        evalJs("window.dispatchEvent(new CustomEvent('val:recover'));")
                        if (bootPending && bootFatalErrors == 0) {
                            view?.evaluateJavascript(
                                "(function(){return !!(document.body && document.body.innerHTML.trim().length > 0);})()"
                            ) { res ->
                                if (res == "true") confirmBootOk()
                            }
                        }
                    }

                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                        runOnUiThread {
                            logConsole("WebView renderer crashed — triggering auto-rollback")
                            rollbackFromWatchdog()
                        }
                        return true
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest) {
                        runOnUiThread { request.grant(request.resources) }
                    }

                    override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                        val msg = "[${cm.messageLevel()}] L${cm.lineNumber()}: ${cm.message()}"
                        if (bootPending && cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            bootFatalErrors++
                        }
                        runOnUiThread { logConsole(msg) }
                        return true
                    }

                    override fun onShowFileChooser(
                        webView: WebView?,
                        filePathCallback: ValueCallback<Array<Uri>>?,
                        fileChooserParams: FileChooserParams?
                    ): Boolean {
                        this@MainActivity.filePathCallback?.onReceiveValue(null)
                        this@MainActivity.filePathCallback = filePathCallback
                        return try {
                            val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                            }
                            @Suppress("DEPRECATION")
                            startActivityForResult(intent, REQ_FILE_CHOOSER)
                            true
                        } catch (_: Exception) {
                            this@MainActivity.filePathCallback = null
                            false
                        }
                    }
                }
            }

            bridge = VALBridge(
                context = this,
                brain = brain,
                db = db,
                wsManager = wsManager,
                voiceEngine = voiceEngine,
                radarEngine = radarEngine,
                screenVision = screenVision,
                alarmScheduler = alarmScheduler,
                overlayManager = overlayManager,
                sensorEngine = sensorEngine,
                onApplyLiveHtml = { code -> applyLiveHtmlInternal(code) },
                onBootOk = { confirmBootOk() },
                onEvalJs = { js -> evalJs(js) },
                onDispatchEvent = { ev, payload -> dispatchEvent(ev, payload) },
                onAgentAction = { action, tabId, payload -> handleAgentAction(action, tabId, payload) },
                onRequestScreenCapture = { requestScreenCaptureInternal() },
                onAuthenticate = { title, subtitle -> authenticateInternal(title, subtitle) },
                onGetLastShare = { lastSharedJson }
            )

            webView.addJavascriptInterface(bridge, "VAL")
            webView.addJavascriptInterface(ContinuousVaultBridge(), "VAL_REC")

            root.addView(
                webView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            // 2. Multi-Tab Floating / Headless Web Agent Layer
            agentLayer = FrameLayout(this)
            root.addView(
                agentLayer,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            // 3. Crash-Proof Native Code Drawer
            drawerLayout = buildCodeDrawer()
            drawerLayout.visibility = View.GONE
            root.addView(
                drawerLayout,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            // 4. Top-Right </> Floating Button
            fabBtn = TextView(this).apply {
                text = "</>"
                setTextColor(Color.parseColor("#00E5FF"))
                textSize = 14f
                typeface = Typeface.MONOSPACE
                setBackgroundColor(Color.parseColor("#AA0B1320"))
                setPadding(24, 14, 24, 14)
                setOnClickListener { openDrawer() }
            }
            val fabParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = 28
                rightMargin = 28
            }
            root.addView(fabBtn, fabParams)

            setContentView(root)

            // Safe post-attach fullscreen, permissions, HTML load & delayed CoreService
            window.decorView.post { runCatching { enableImmersiveFullscreen() } }
            runCatching { requestBasicPermissions() }
            loadCurrentLiveHtml()

            val crashFile = File(filesDir, "last_crash.txt")
            if (crashFile.exists() && crashFile.length() > 0) {
                logConsole("PREV CRASH:\n" + crashFile.readText().take(400))
            }

            mainHandler.postDelayed({ startCoreServiceSafe() }, 1200L)
        } catch (t: Throwable) {
            saveCrashText(t)
            showCrashScreen(t)
        }
    }

    private fun installCrashLogger() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            saveCrashText(throwable)
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun saveCrashText(t: Throwable) {
        runCatching {
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            File(filesDir, "last_crash.txt").writeText(sw.toString())
        }
    }

    private fun showCrashScreen(t: Throwable) {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        val trace = sw.toString()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0F19"))
            setPadding(32, 48, 32, 32)
        }
        val title = TextView(this).apply {
            text = "VAL OS SAFE-BOOT CRASH REPORT"
            setTextColor(Color.parseColor("#FF5252"))
            textSize = 18f
            typeface = Typeface.MONOSPACE
        }
        val copyBtn = Button(this).apply {
            text = "COPY ERROR"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#0284C7"))
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("VAL_CRASH", trace))
                Toast.makeText(this@MainActivity, "Crash log copied!", Toast.LENGTH_SHORT).show()
            }
        }
        val scroll = ScrollView(this)
        val body = TextView(this).apply {
            text = trace
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(0, 20, 0, 20)
        }
        scroll.addView(body)
        root.addView(title)
        root.addView(copyBtn)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        runCatching { captureShareIntent(intent) }
        if (lastSharedJson != "{}") {
            dispatchEvent("val:share", lastSharedJson)
        }
    }

    private fun captureShareIntent(intent: Intent?) {
        intent ?: return
        if (intent.action == Intent.ACTION_SEND) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
            val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: ""
            val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
            val obj = JSONObject().apply {
                put("type", intent.type ?: "text/plain")
                put("subject", subject)
                put("text", text)
                put("uri", streamUri?.toString() ?: "")
                put("time", System.currentTimeMillis())
            }
            lastSharedJson = obj.toString()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebSettings(s: WebSettings) {
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.allowFileAccess = true
        s.allowContentAccess = true
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
    }

    // ==================== 5-SEC BOOT WATCHDOG ====================
    private fun startBootWatchdog() {
        cancelBootWatchdog()
        bootPending = true
        bootFatalErrors = 0
        bootWatchdogRunnable = Runnable {
            if (bootPending) {
                logConsole("5-sec Boot Watchdog triggered — rolling back!")
                rollbackFromWatchdog()
            }
        }
        mainHandler.postDelayed(bootWatchdogRunnable!!, 5000L)
    }

    private fun confirmBootOk() {
        mainHandler.post {
            bootPending = false
            cancelBootWatchdog()
        }
    }

    private fun cancelBootWatchdog() {
        bootWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        bootWatchdogRunnable = null
    }

    private fun rollbackFromWatchdog() {
        bootPending = false
        cancelBootWatchdog()
        val files = getUndoDir().listFiles()?.sortedByDescending { it.name }
        if (!files.isNullOrEmpty()) {
            val prev = files.first()
            val code = prev.readText()
            prev.delete()
            getLiveHtmlFile().writeText(code)
            webView.loadDataWithBaseURL("https://val.local/", code, "text/html", "UTF-8", null)
            Toast.makeText(this, "VAL Watchdog: Auto-rolled back!", Toast.LENGTH_LONG).show()
        } else {
            webView.loadDataWithBaseURL("https://val.local/", defaultHtml, "text/html", "UTF-8", null)
        }
    }

    // ==================== MULTI-TAB FLOATING WEB AGENT ====================
    private fun handleAgentAction(action: String, tabId: String, payload: String): String {
        val id = tabId.ifBlank { "default" }
        return when (action) {
            "open" -> {
                mainHandler.post {
                    val wv = agentTabs[id] ?: WebView(this).apply {
                        setLayerType(View.LAYER_TYPE_HARDWARE, null)
                        configureWebSettings(settings)
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#0B1320"))
                            setStroke(3, Color.parseColor("#00E5FF"))
                            cornerRadius = 18f
                        }
                        setPadding(4, 4, 4, 4)
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                val ev = JSONObject().put("id", id).put("url", url ?: "").toString()
                                dispatchEvent("val:agent_loaded", ev)
                            }
                        }
                        visibility = View.GONE
                        val lp = FrameLayout.LayoutParams(900, 650).apply {
                            leftMargin = 80
                            topMargin = 100
                        }
                        agentLayer.addView(this, lp)
                        agentTabs[id] = this
                    }
                    if (payload.startsWith("html:")) {
                        wv.loadDataWithBaseURL("https://val.agent/", payload.removePrefix("html:"), "text/html", "UTF-8", null)
                    } else {
                        wv.loadUrl(payload)
                    }
                }
                "OK"
            }
            "show" -> {
                mainHandler.post {
                    val wv = agentTabs[id] ?: return@post
                    val parts = payload.split(",").mapNotNull { it.trim().toIntOrNull() }
                    val x = parts.getOrElse(0) { 80 }
                    val y = parts.getOrElse(1) { 100 }
                    val w = parts.getOrElse(2) { 960 }.coerceAtLeast(200)
                    val h = parts.getOrElse(3) { 640 }.coerceAtLeast(160)
                    val lp = FrameLayout.LayoutParams(w, h).apply {
                        leftMargin = x.coerceAtLeast(0)
                        topMargin = y.coerceAtLeast(0)
                    }
                    wv.layoutParams = lp
                    wv.visibility = View.VISIBLE
                    wv.bringToFront()
                }
                "OK"
            }
            "hide" -> {
                mainHandler.post { agentTabs[id]?.visibility = View.GONE }
                "OK"
            }
            "eval" -> {
                mainHandler.post {
                    val wv = agentTabs[id] ?: return@post
                    wv.evaluateJavascript(payload) { res ->
                        val ev = JSONObject().put("id", id).put("result", res ?: "null").toString()
                        dispatchEvent("val:agent_eval", ev)
                    }
                }
                "OK"
            }
            "close" -> {
                mainHandler.post {
                    agentTabs.remove(id)?.let { wv ->
                        agentLayer.removeView(wv)
                        runCatching { wv.stopLoading(); wv.loadUrl("about:blank"); wv.destroy() }
                    }
                }
                "OK"
            }
            "list" -> {
                val arr = JSONArray()
                agentTabs.keys.forEach { arr.put(it) }
                arr.toString()
            }
            else -> "ERROR: Unknown action"
        }
    }

    private fun closeAllAgentTabs() {
        val ids = agentTabs.keys.toList()
        ids.forEach { id ->
            agentTabs.remove(id)?.let { wv ->
                if (::agentLayer.isInitialized) agentLayer.removeView(wv)
                runCatching { wv.stopLoading(); wv.destroy() }
            }
        }
    }

    // ==================== SCREEN VISION & FILE PICKER RESULTS ====================
    private fun requestScreenCaptureInternal(): Boolean {
        return try {
            mainHandler.post {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                @Suppress("DEPRECATION")
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_SCREEN_CAPTURE)
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_FILE_CHOOSER -> {
                val cb = filePathCallback
                filePathCallback = null
                if (cb == null) return
                val results = WebChromeClient.FileChooserParams.parseResult(resultCode, data)
                cb.onReceiveValue(results)
            }
            REQ_SCREEN_CAPTURE -> {
                if (resultCode == RESULT_OK && data != null) {
                    VALCoreService.onProjectionReady = {
                        mainHandler.post {
                            runCatching {
                                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                val mp = mpm.getMediaProjection(resultCode, data)
                                if (mp != null) {
                                    screenVision.attachProjection(mp)
                                    dispatchEvent("val:screen_ready", """{"ready":true}""")
                                } else {
                                    dispatchEvent("val:screen_ready", """{"ready":false}""")
                                }
                            }.onFailure {
                                dispatchEvent("val:screen_ready", JSONObject().put("ready", false).put("error", it.message).toString())
                            }
                        }
                    }
                    val svcIntent = Intent(this, VALCoreService::class.java).apply {
                        action = VALCoreService.ACTION_ENABLE_PROJECTION
                    }
                    runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svcIntent)
                        else startService(svcIntent)
                    }
                } else {
                    dispatchEvent("val:screen_ready", """{"ready":false,"denied":true}""")
                }
            }
        }
    }

    // ==================== BIOMETRIC / PIN SECURITY GATE ====================
    private fun authenticateInternal(title: String, subtitle: String) {
        mainHandler.post {
            runCatching {
                val builder = BiometricPrompt.Builder(this)
                    .setTitle(title)
                    .setSubtitle(subtitle)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                            BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                } else {
                    @Suppress("DEPRECATION")
                    builder.setDeviceCredentialAllowed(true)
                }
                val prompt = builder.build()
                prompt.authenticate(
                    CancellationSignal(),
                    mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            dispatchEvent("val:auth_result", """{"success":true}""")
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            dispatchEvent(
                                "val:auth_result",
                                JSONObject().put("success", false).put("error", errString?.toString() ?: "error").toString()
                            )
                        }

                        override fun onAuthenticationFailed() {
                            dispatchEvent("val:auth_result", """{"success":false,"error":"mismatch"}""")
                        }
                    }
                )
            }.onFailure {
                dispatchEvent(
                    "val:auth_result",
                    JSONObject().put("success", false).put("error", it.message ?: "unavailable").toString()
                )
            }
        }
    }

    // ==================== CORE SERVICE, PERMISSIONS & FULLSCREEN ====================
    private fun startCoreServiceSafe() {
        runCatching {
            val intent = Intent(this, VALCoreService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
        }.onFailure {
            logConsole("CoreService skipped: ${it.message}")
        }
    }

    private fun requestBasicPermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1001)
        }
    }

    private fun enableImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        }
    }

    // ==================== VAULT STORAGE & UNDO ====================
    private fun hasAllFilesAccess(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()
    }

    private fun getBaseVaultDir(): File {
        val dir = if (hasAllFilesAccess()) {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "VAL_OS")
        } else {
            filesDir
        }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun getLiveHtmlFile(): File = File(getBaseVaultDir(), "val_live_index.html")

    private fun getUndoDir(): File {
        val dir = File(getBaseVaultDir(), "undo_history")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun saveUndoSnapshot(currentCode: String) {
        if (currentCode.isBlank()) return
        runCatching {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            File(getUndoDir(), "undo_$ts.html").writeText(currentCode)
            val all = getUndoDir().listFiles()?.sortedBy { it.name } ?: return
            if (all.size > 10) {
                all.take(all.size - 10).forEach { it.delete() }
            }
        }
    }

    private fun applyLiveHtmlInternal(code: String): Boolean {
        return try {
            val liveFile = getLiveHtmlFile()
            if (liveFile.exists()) saveUndoSnapshot(liveFile.readText())
            liveFile.writeText(code)
            runOnUiThread {
                startBootWatchdog()
                webView.loadDataWithBaseURL("https://val.local/", code, "text/html", "UTF-8", null)
                logConsole("Applied live HTML (${code.length} chars) | Watchdog armed")
            }
            true
        } catch (e: Exception) {
            runOnUiThread { logConsole("Apply error: ${e.message}") }
            false
        }
    }

    private fun loadCurrentLiveHtml() {
        val liveFile = getLiveHtmlFile()
        val html = if (liveFile.exists() && liveFile.length() > 20) {
            liveFile.readText()
        } else {
            defaultHtml
        }
        startBootWatchdog()
        webView.loadDataWithBaseURL("https://val.local/", html, "text/html", "UTF-8", null)
    }

    // ==================== NATIVE CODE DRAWER ====================
    private fun buildCodeDrawer(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F2070B14"))
            setPadding(20, 28, 20, 20)
        }

        val barScroll = HorizontalScrollView(this)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        fun mkBtn(label: String, colorHex: String, onClick: () -> Unit): Button {
            return Button(this).apply {
                text = label
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor(colorHex))
                textSize = 12f
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = 12 }
                layoutParams = lp
                setOnClickListener { onClick() }
            }
        }

        bar.addView(mkBtn("UNDO", "#334155") { performUndo() })
        bar.addView(mkBtn("COPY", "#1E3A5F") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("VAL_CODE", codeEditor.text.toString()))
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
        })
        bar.addView(mkBtn("PASTE", "#1E3A5F") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val txt = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
            if (txt.isNotEmpty()) {
                codeEditor.setText(txt)
                Toast.makeText(this, "Pasted ${txt.length} chars", Toast.LENGTH_SHORT).show()
            }
        })
        bar.addView(mkBtn("APPLY", "#0284C7") {
            val code = codeEditor.text.toString()
            if (applyLiveHtmlInternal(code)) {
                closeDrawer()
                Toast.makeText(this, "VAL OS Updated", Toast.LENGTH_SHORT).show()
            }
        })
        bar.addView(mkBtn("CRASH LOG", "#7C2D12") {
            val f = File(filesDir, "last_crash.txt")
            codeEditor.setText(if (f.exists()) f.readText() else "No crash log recorded.")
        })
        bar.addView(mkBtn("RESET", "#991B1B") {
            applyLiveHtmlInternal(defaultHtml)
            codeEditor.setText(defaultHtml)
            closeDrawer()
        })
        bar.addView(mkBtn("X", "#475569") { closeDrawer() })

        barScroll.addView(bar)
        container.addView(barScroll)

        codeEditor = EditText(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            setBackgroundColor(Color.parseColor("#0F172A"))
            typeface = Typeface.MONOSPACE
            textSize = 12f
            gravity = Gravity.TOP or Gravity.START
            setPadding(16, 16, 16, 16)
        }
        val editorLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply { topMargin = 14; bottomMargin = 12 }
        container.addView(codeEditor, editorLp)

        consoleText = TextView(this).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            setBackgroundColor(Color.parseColor("#020617"))
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setPadding(14, 10, 14, 10)
            maxLines = 4
            text = "VAL Microkernel v3.4 Safe-Boot Console Ready"
        }
        container.addView(
            consoleText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        return container
    }

    private fun openDrawer() {
        val liveFile = getLiveHtmlFile()
        codeEditor.setText(if (liveFile.exists()) liveFile.readText() else defaultHtml)
        val undoCount = getUndoDir().listFiles()?.size ?: 0
        logConsole("Vault: ${liveFile.absolutePath} | Undo slots: $undoCount/10")
        drawerLayout.visibility = View.VISIBLE
        fabBtn.visibility = View.GONE
    }

    private fun closeDrawer() {
        drawerLayout.visibility = View.GONE
        fabBtn.visibility = View.VISIBLE
        runCatching { enableImmersiveFullscreen() }
    }

    private fun performUndo() {
        val files = getUndoDir().listFiles()?.sortedByDescending { it.name }
        if (files.isNullOrEmpty()) {
            Toast.makeText(this, "No undo history", Toast.LENGTH_SHORT).show()
            return
        }
        val latest = files.first()
        val prevCode = latest.readText()
        latest.delete()
        getLiveHtmlFile().writeText(prevCode)
        codeEditor.setText(prevCode)
        webView.loadDataWithBaseURL("https://val.local/", prevCode, "text/html", "UTF-8", null)
        Toast.makeText(this, "Rolled back", Toast.LENGTH_SHORT).show()
    }

    private fun logConsole(msg: String) {
        if (::consoleText.isInitialized) {
            consoleText.text = msg
        }
    }

    private fun dispatchEvent(eventName: String, jsonPayload: String) {
        val quoted = JSONObject.quote(jsonPayload)
        evalJs("window.dispatchEvent(new CustomEvent('$eventName',{detail:JSON.parse($quoted)}));")
    }

    private fun evalJs(js: String) {
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    private inner class ContinuousVaultBridge {
        private fun getRecDir(): File {
            val dir = if (hasAllFilesAccess()) {
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "VAL_OS_CONTINUOUS")
            } else {
                File(filesDir, "VAL_OS_CONTINUOUS")
            }
            if (!dir.exists()) dir.mkdirs()
            return dir
        }

        @JavascriptInterface
        fun pushState(json: String): Boolean {
            return try {
                val dir = getRecDir()
                File(dir, "val_continuous_latest.json").writeText(json)
                File(dir, "events_1s.jsonl").appendText(json.replace("\n", " ") + "\n")
                true
            } catch (e: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun getLatestState(): String {
            return try {
                val f = File(getRecDir(), "val_continuous_latest.json")
                if (f.exists()) f.readText() else ""
            } catch (e: Exception) {
                ""
            }
        }
    }

    override fun onDestroy() {
        cancelBootWatchdog()
        runCatching { filePathCallback?.onReceiveValue(null); filePathCallback = null }
        runCatching { closeAllAgentTabs() }
        if (::bridge.isInitialized) runCatching { bridge.shutdown() }
        if (::wsManager.isInitialized) runCatching { wsManager.closeAll() }
        if (::voiceEngine.isInitialized) runCatching { voiceEngine.shutdown() }
        if (::radarEngine.isInitialized) runCatching { radarEngine.stopUdpListener() }
        if (::screenVision.isInitialized) runCatching { screenVision.release() }
        if (::sensorEngine.isInitialized) runCatching { sensorEngine.stopAll() }
        if (::overlayManager.isInitialized) runCatching { overlayManager.hide() }
        if (::brain.isInitialized) runCatching { brain.unloadModel() }
        if (::db.isInitialized) runCatching { db.closeAll() }
        super.onDestroy()
    }
}
