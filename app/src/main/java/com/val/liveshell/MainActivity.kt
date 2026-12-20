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
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var brain: LocalBrainManager
    private lateinit var db: VALDatabase
    private lateinit var bridge: VALBridge

    private lateinit var drawerLayout: LinearLayout
    private lateinit var codeEditor: EditText
    private lateinit var consoleText: TextView
    private lateinit var fabBtn: TextView

    private val defaultHtml = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>VAL OS Microkernel v3</title>
<style>
  html,body{margin:0;padding:0;width:100%;height:100%;background:#04070d;color:#d6f0ff;font-family:monospace;display:flex;align-items:center;justify-content:center;flex-direction:column;text-align:center;}
  h1{color:#00e5ff;letter-spacing:3px;margin:0 0 10px;}
  p{opacity:.75;max-width:480px;line-height:1.5;padding:0 16px;}
  .badge{margin-top:16px;padding:8px 14px;border:1px solid #00e5ff55;border-radius:8px;background:#0a1628;font-size:13px;}
</style>
</head>
<body>
  <h1>VAL OS v3 READY</h1>
  <p>Microkernel v3 native engine active. Tap <b>&lt;/&gt;</b> at top-right to paste <b>val_os_brain_v2.html</b> and hit <b>APPLY</b>.</p>
  <div class="badge" id="st">Checking native bridge...</div>
  <script>
    try {
      const s = JSON.parse(VAL.getSystemStats());
      document.getElementById('st').textContent =
        'RAM Free: ' + s.freeRamMb + ' MB | Battery: ' + s.battery + '% | Service: ' + (s.coreService ? 'ON' : 'STARTING');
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
        enableImmersiveFullscreen()
        requestBasicPermissions()

        brain = LocalBrainManager(this)
        db = VALDatabase(this)

        VALCoreService.onFreezeCallback = {
            brain.unloadModel()
            evalJs("window.dispatchEvent(new CustomEvent('val:safe_freeze'));")
        }
        startCoreServiceSafe()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 1. Hardware-Accelerated WebView
        webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    evalJs("window.dispatchEvent(new CustomEvent('val:recover'));")
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread { request.grant(request.resources) }
                }

                override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                    val msg = "[${cm.messageLevel()}] L${cm.lineNumber()}: ${cm.message()}"
                    runOnUiThread { logConsole(msg) }
                    return true
                }
            }
        }

        bridge = VALBridge(
            context = this,
            brain = brain,
            db = db,
            onApplyLiveHtml = { code -> applyLiveHtmlInternal(code) },
            onEvalJs = { js -> evalJs(js) }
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

        // 2. Crash-Proof Native Code Drawer
        drawerLayout = buildCodeDrawer()
        drawerLayout.visibility = View.GONE
        root.addView(
            drawerLayout,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // 3. Top-Right </> Floating Button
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
        loadCurrentLiveHtml()
    }

    private fun startCoreServiceSafe() {
        runCatching {
            val intent = Intent(this, VALCoreService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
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
                webView.loadDataWithBaseURL("https://val.local/", code, "text/html", "UTF-8", null)
                logConsole("Applied live HTML (${code.length} chars) | Vault: ${liveFile.absolutePath}")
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
        webView.loadDataWithBaseURL("https://val.local/", html, "text/html", "UTF-8", null)
    }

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
            text = "VAL Microkernel v3 Console Ready"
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
        enableImmersiveFullscreen()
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
        runCatching { bridge.shutdown() }
        runCatching { brain.unloadModel() }
        runCatching { db.closeAll() }
        super.onDestroy()
    }
}
