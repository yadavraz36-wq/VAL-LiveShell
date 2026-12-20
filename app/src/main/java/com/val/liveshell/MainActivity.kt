package com.`val`.liveshell

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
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
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var valBridge: VALBridge
    private lateinit var toggleBtn: Button
    private lateinit var codeDrawer: LinearLayout
    private lateinit var codeEditor: EditText
    private lateinit var consoleBar: TextView
    private var currentAppliedCode: String = ""

    private val importFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            val fileName = getFileNameFromUri(uri)
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes == null || bytes.isEmpty()) {
                Toast.makeText(this, "File empty or unreadable", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            val extracted = readHtmlFromBytes(bytes, fileName)
            if (extracted.isBlank()) {
                Toast.makeText(this, "No HTML found in $fileName", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            applyNewCode(extracted, "Imported: $fileName")
        } catch (e: Exception) {
            Toast.makeText(this, "Import error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun getStorageDir(): File {
        val hasAllFiles = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            Environment.isExternalStorageManager()
        if (hasAllFiles) {
            val extDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
                "VAL_OS"
            )
            if (extDir.exists() || extDir.mkdirs()) {
                return extDir
            }
        }
        return filesDir
    }

    private fun getLiveFile(): File = File(getStorageDir(), "val_live_index.html")

    private fun getHistoryDir(): File = File(getStorageDir(), "undo_history").apply { mkdirs() }

    private fun saveToHistory(code: String) {
        if (code.isBlank()) return
        try {
            val histDir = getHistoryDir()
            File(histDir, "v_${System.currentTimeMillis()}.html").writeText(code)
            val all = histDir.listFiles()?.sortedBy { it.name } ?: return
            if (all.size > 10) {
                for (i in 0 until (all.size - 10)) {
                    all[i].delete()
                }
            }
        } catch (_: Exception) {}
    }

    private fun applyNewCode(newCode: String, toastMessage: String) {
        if (newCode != currentAppliedCode) {
            saveToHistory(currentAppliedCode)
        }
        getLiveFile().writeText(newCode)
        currentAppliedCode = newCode
        codeEditor.setText(newCode)
        renderHtml(newCode)
        updateStorageStatus()
        closeDrawer()
        Toast.makeText(this, toastMessage, Toast.LENGTH_SHORT).show()
    }

    private fun getFileNameFromUri(uri: Uri): String {
        var result = "imported_file"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIdx >= 0) {
                    result = cursor.getString(nameIdx) ?: result
                }
            }
        } catch (_: Exception) {}
        return result
    }

    private fun extractHtmlSmart(input: String): Pair<String, Boolean> {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return Pair("", false)

        val lower = trimmed.lowercase()
        val htmlEndIdx = lower.lastIndexOf("</html>")

        // 1. Full HTML with DOCTYPE
        val doctypeIdx = lower.indexOf("<!doctype html")
        if (doctypeIdx != -1 && htmlEndIdx > doctypeIdx) {
            val extracted = trimmed.substring(doctypeIdx, htmlEndIdx + 7).trim()
            return Pair(extracted, extracted.length < trimmed.length)
        }

        // 2. Full HTML starting with <html
        val htmlStartIdx = lower.indexOf("<html")
        if (htmlStartIdx != -1 && htmlEndIdx > htmlStartIdx) {
            val extracted = trimmed.substring(htmlStartIdx, htmlEndIdx + 7).trim()
            return Pair(extracted, extracted.length < trimmed.length)
        }

        // 3. Markdown code fence ```html ... ```
        val fenceRegex = Regex("```(?:html|htm)?\\s*\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        val match = fenceRegex.find(trimmed)
        if (match != null) {
            val inside = match.groupValues[1].trim()
            if (inside.isNotEmpty()) {
                return Pair(inside, true)
            }
        }

        return Pair(trimmed, false)
    }

    private fun readHtmlFromBytes(bytes: ByteArray, fileName: String): String {
        val isZip = fileName.endsWith(".zip", ignoreCase = true) ||
            (bytes.size >= 4 &&
                bytes[0] == 0x50.toByte() &&
                bytes[1] == 0x4B.toByte() &&
                bytes[2] == 0x03.toByte() &&
                bytes[3] == 0x04.toByte())

        if (isZip) {
            var indexHtml: String? = null
            var anyHtml: String? = null
            var anyTxt: String? = null
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val name = entry.name.lowercase()
                        if (!name.startsWith("__macosx/") && !name.contains("/.")) {
                            when {
                                name.endsWith("index.html") -> {
                                    indexHtml = zis.readBytes().toString(Charsets.UTF_8)
                                }
                                anyHtml == null && (name.endsWith(".html") || name.endsWith(".htm")) -> {
                                    anyHtml = zis.readBytes().toString(Charsets.UTF_8)
                                }
                                anyTxt == null && name.endsWith(".txt") -> {
                                    anyTxt = zis.readBytes().toString(Charsets.UTF_8)
                                }
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            val raw = indexHtml ?: anyHtml ?: anyTxt ?: ""
            return extractHtmlSmart(raw).first
        }

        val raw = bytes.toString(Charsets.UTF_8)
        return extractHtmlSmart(raw).first
    }

    private fun importLatestFromDownloads() {
        val hasAllFiles = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            Environment.isExternalStorageManager()
        if (!hasAllFiles) {
            Toast.makeText(this, "Enable ALL FILES permission or use IMPORT", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val allowed = setOf("html", "htm", "zip", "txt")
            val latestFile = dlDir.listFiles()
                ?.filter { it.isFile && it.extension.lowercase() in allowed && it.length() > 0L }
                ?.maxByOrNull { it.lastModified() }

            if (latestFile == null) {
                Toast.makeText(this, "No .html/.zip/.txt found in Downloads", Toast.LENGTH_SHORT).show()
                return
            }

            val extracted = readHtmlFromBytes(latestFile.readBytes(), latestFile.name)
            if (extracted.isBlank()) {
                Toast.makeText(this, "No HTML found inside ${latestFile.name}", Toast.LENGTH_SHORT).show()
                return
            }

            applyNewCode(extracted, "Loaded: ${latestFile.name}")
        } catch (e: Exception) {
            Toast.makeText(this, "Error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateStorageStatus() {
        if (!::consoleBar.isInitialized) return
        val isExt = getStorageDir() != filesDir
        val histCount = getHistoryDir().listFiles()?.size ?: 0
        consoleBar.setTextColor(Color.parseColor("#00E5FF"))
        consoleBar.text = if (isExt) {
            "READY | Backup: /Documents/VAL_OS | Undo slots: $histCount"
        } else {
            "READY | Backup: App Internal (Enable ALL FILES for permanent) | Undo: $histCount"
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableFullscreen()
        valBridge = VALBridge(this)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#05080D"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. LIVE WEBVIEW ENGINE
        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#05080D"))
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            addJavascriptInterface(valBridge, "VAL")
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                    val text = "[${msg.messageLevel()}] L${msg.lineNumber()}: ${msg.message()}"
                    runOnUiThread {
                        if (::consoleBar.isInitialized) {
                            consoleBar.text = text
                            consoleBar.setTextColor(
                                if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR)
                                    Color.parseColor("#FF5252")
                                else
                                    Color.parseColor("#00E5FF")
                            )
                        }
                    }
                    return true
                }

                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread { request.grant(request.resources) }
                }
            }
        }
        root.addView(webView)

        // 2. NATIVE FLOATING CODE BUTTON (</>)
        toggleBtn = Button(this).apply {
            text = "</>"
            setTextColor(Color.parseColor("#00FFCC"))
            textSize = 13f
            typeface = Typeface.MONOSPACE
            isAllCaps = false
            background = makePillBg("#CC0A121C", "#00FFCC", 20)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(38)
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(14)
                marginEnd = dp(14)
            }
            setOnClickListener { openDrawer() }
        }
        root.addView(toggleBtn)

        // 3. NATIVE CODE DRAWER (CRASH-PROOF LAYER)
        codeDrawer = buildCodeDrawer()
        root.addView(codeDrawer)

        setContentView(root)

        val liveFile = getLiveFile()
        currentAppliedCode = if (liveFile.exists()) liveFile.readText() else defaultStarterHtml()
        codeEditor.setText(currentAppliedCode)
        renderHtml(currentAppliedCode)
        updateStorageStatus()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (codeDrawer.visibility == View.VISIBLE) {
                    closeDrawer()
                } else if (webView.canGoBack()) {
                    webView.goBack()
                }
            }
        })
    }

    private fun buildCodeDrawer(): LinearLayout {
        val drawerWidth = (resources.displayMetrics.widthPixels * 0.58f).toInt().coerceAtLeast(dp(360))
        val drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = makePillBg("#F5070C12", "#00FFCC", 12)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                drawerWidth,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply {
                gravity = Gravity.END
                topMargin = dp(8)
                bottomMargin = dp(8)
                marginEnd = dp(8)
            }
        }

        // Row 1: Title + Quick File Import + Close
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }

        val title = TextView(this).apply {
            text = "VAL CODE v3"
            setTextColor(Color.parseColor("#00FFCC"))
            textSize = 13f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerRow.addView(title)

        headerRow.addView(makeActionBtn("IMPORT", "#1B2E1E", "#69F0AE") {
            importFileLauncher.launch(arrayOf("*/*"))
        })

        headerRow.addView(makeActionBtn("LATEST", "#1A2538", "#82B1FF") {
            importLatestFromDownloads()
        })

        headerRow.addView(makeActionBtn("X", "#1E2630", "#FFFFFF") {
            closeDrawer()
        })

        drawer.addView(headerRow)

        // Row 2: Editor Actions (Scrollable for split-screen / portrait safety)
        val actionScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        val actionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        actionBar.addView(makeActionBtn("UNDO", "#2B2410", "#FFD54F", firstBtn = true) {
            val files = getHistoryDir().listFiles()?.sortedBy { it.name } ?: emptyList()
            if (files.isEmpty()) {
                Toast.makeText(this, "No previous version to undo", Toast.LENGTH_SHORT).show()
            } else {
                val lastFile = files.last()
                val restored = lastFile.readText()
                lastFile.delete()
                getLiveFile().writeText(restored)
                currentAppliedCode = restored
                codeEditor.setText(restored)
                renderHtml(restored)
                updateStorageStatus()
                Toast.makeText(this, "Undo restored (${files.size - 1} left)", Toast.LENGTH_SHORT).show()
            }
        })

        actionBar.addView(makeActionBtn("COPY", "#142634", "#80D8FF") {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("VAL Code", codeEditor.text.toString()))
            Toast.makeText(this, "Code Copied", Toast.LENGTH_SHORT).show()
        })

        actionBar.addView(makeActionBtn("PASTE", "#142634", "#00E5FF") {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cb.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val raw = clip.getItemAt(0).coerceToText(this).toString()
                val (cleaned, wasExtracted) = extractHtmlSmart(raw)
                codeEditor.setText(cleaned)
                val msg = if (wasExtracted) "Smart Paste: HTML extracted" else "Pasted from Clipboard"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Clipboard empty", Toast.LENGTH_SHORT).show()
            }
        })

        actionBar.addView(makeActionBtn("APPLY", "#004D40", "#00FFCC") {
            val raw = codeEditor.text.toString()
            val (cleaned, _) = extractHtmlSmart(raw)
            applyNewCode(cleaned, "VAL Updated Live")
        })

        actionBar.addView(makeActionBtn("RESET", "#4A1010", "#FF6E6E") {
            saveToHistory(currentAppliedCode)
            val safe = defaultStarterHtml()
            getLiveFile().writeText(safe)
            currentAppliedCode = safe
            codeEditor.setText(safe)
            renderHtml(safe)
            updateStorageStatus()
            Toast.makeText(this, "Safe Mode Restored (Undo available)", Toast.LENGTH_SHORT).show()
        })

        actionScroll.addView(actionBar)
        drawer.addView(actionScroll)

        // Monospace Code Editor
        codeEditor = EditText(this).apply {
            setBackgroundColor(Color.parseColor("#04070B"))
            setTextColor(Color.parseColor("#D6F8FF"))
            setHintTextColor(Color.parseColor("#557080"))
            hint = "Paste, edit, or IMPORT (.html / .zip / .txt) VAL code here..."
            textSize = 12f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            isVerticalScrollBarEnabled = true
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        drawer.addView(codeEditor)

        // Live Console Bar
        consoleBar = TextView(this).apply {
            text = "CONSOLE: Ready"
            setTextColor(Color.parseColor("#00E5FF"))
            setBackgroundColor(Color.parseColor("#0B131E"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            maxLines = 2
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        drawer.addView(consoleBar)

        return drawer
    }

    private fun makeActionBtn(
        label: String,
        bgHex: String,
        textHex: String,
        firstBtn: Boolean = false,
        onClick: () -> Unit
    ): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.parseColor(textHex))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = makePillBg(bgHex, textHex, 8)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34)
            ).apply {
                if (!firstBtn) marginStart = dp(6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makePillBg(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun openDrawer() {
        updateStorageStatus()
        codeDrawer.visibility = View.VISIBLE
        toggleBtn.visibility = View.GONE
    }

    private fun closeDrawer() {
        codeDrawer.visibility = View.GONE
        toggleBtn.visibility = View.VISIBLE
    }

    private fun renderHtml(html: String) {
        webView.loadDataWithBaseURL("https://val.local/", html, "text/html", "UTF-8", null)
    }

    private fun enableFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableFullscreen()
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    override fun onDestroy() {
        valBridge.shutdown()
        webView.destroy()
        super.onDestroy()
    }

    private fun defaultStarterHtml(): String {
        return """
<!DOCTYPE html>
<html>
<head>
<meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=no">
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; font-family: monospace; }
  body {
    background: radial-gradient(circle at center, #081826 0%, #03070c 100%);
    color: #00ffcc;
    height: 100vh;
    overflow: hidden;
    display: flex;
    flex-direction: column;
    padding: 24px;
  }
  .top { display: flex; justify-content: space-between; align-items: center; border-bottom: 1px solid #00ffcc44; padding-bottom: 14px; padding-right: 68px; }
  .title { font-size: 26px; font-weight: bold; letter-spacing: 4px; text-shadow: 0 0 12px #00ffcc88; }
  .stats { font-size: 14px; color: #80f0ff; }
  .controls { display: flex; gap: 10px; margin: 16px 0; flex-wrap: wrap; }
  .btn {
    background: #0b2230;
    color: #00ffcc;
    border: 1px solid #00ffcc88;
    padding: 8px 14px;
    border-radius: 8px;
    font-size: 13px;
  }
  .btn:active { background: #00ffcc; color: #03070c; }
  .grid {
    flex: 1;
    overflow-y: auto;
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(150px, 1fr));
    gap: 12px;
    padding-top: 8px;
  }
  .app-card {
    background: #0a1824cc;
    border: 1px solid #00ffcc33;
    border-radius: 10px;
    padding: 14px;
    color: #d6f8ff;
    font-size: 13px;
    text-align: center;
  }
  .app-card:active { border-color: #00ffcc; background: #103245; }
</style>
</head>
<body>
  <div class="top">
    <div class="title">VAL OS // LIVE SHELL v3</div>
    <div class="stats" id="stats">BOOTING...</div>
  </div>
  <div class="controls">
    <button class="btn" onclick="VAL.openSettings('app_info')">ALLOW RESTRICTED</button>
    <button class="btn" onclick="VAL.openSettings('storage')">ALL FILES</button>
    <button class="btn" onclick="VAL.openSettings('overlay')">OVERLAY</button>
    <button class="btn" onclick="VAL.openSettings('home')">SET DEFAULT HOME</button>
    <button class="btn" onclick="VAL.speak('VAL Live Shell Version 3 Online')">TEST VOICE</button>
  </div>
  <div class="grid" id="apps">Loading apps...</div>

<script>
  function updateStats() {
    try {
      var info = JSON.parse(VAL.getDeviceInfo());
      var now = new Date().toLocaleTimeString();
      document.getElementById('stats').innerText =
        info.model + ' | BAT ' + info.battery + '% | ' + now;
    } catch (e) {
      document.getElementById('stats').innerText = 'LIVE MODE';
    }
  }

  function loadApps() {
    try {
      var apps = JSON.parse(VAL.getInstalledApps());
      var grid = document.getElementById('apps');
      grid.innerHTML = '';
      for (var i = 0; i < apps.length; i++) {
        (function(app) {
          var div = document.createElement('div');
          div.className = 'app-card';
          div.innerText = app.name;
          div.onclick = function() {
            VAL.vibrate(25);
            VAL.launchApp(app.pkg);
          };
          grid.appendChild(div);
        })(apps[i]);
      }
    } catch (e) {
      document.getElementById('apps').innerText = 'Error: ' + e;
    }
  }

  updateStats();
  setInterval(updateStats, 1000);
  loadApps();
</script>
</body>
</html>
        """.trimIndent()
    }
}
