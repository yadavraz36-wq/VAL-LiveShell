package com.`val`.liveshell


import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var valBridge: VALBridge
    private lateinit var codeDrawer: LinearLayout
    private lateinit var codeEditor: EditText
    private lateinit var consoleBar: TextView
    private lateinit var liveFile: File

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableFullscreen()
        liveFile = File(filesDir, "val_live_index.html")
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
        val toggleBtn = Button(this).apply {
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
            setOnClickListener { toggleDrawer() }
        }
        root.addView(toggleBtn)

        // 3. NATIVE CODE DRAWER (CRASH-PROOF LAYER)
        codeDrawer = buildCodeDrawer()
        root.addView(codeDrawer)

        setContentView(root)

        // Load saved VAL code or starter HUD
        val initialCode = if (liveFile.exists()) liveFile.readText() else defaultStarterHtml()
        codeEditor.setText(initialCode)
        renderHtml(initialCode)

        // Back button handling (Launcher safe)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (codeDrawer.visibility == View.VISIBLE) {
                    codeDrawer.visibility = View.GONE
                } else if (webView.canGoBack()) {
                    webView.goBack()
                }
            }
        })
    }

    private fun buildCodeDrawer(): LinearLayout {
        val drawerWidth = (resources.displayMetrics.widthPixels * 0.52f).toInt().coerceAtLeast(dp(320))
        val drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = makePillBg("#F2070C12", "#00FFCC", 12)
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

        // Top Action Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        val title = TextView(this).apply {
            text = "VAL LIVE CODE"
            setTextColor(Color.parseColor("#00FFCC"))
            textSize = 14f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(title)

        topBar.addView(makeActionBtn("PASTE", "#142634", "#00E5FF") {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cb.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val pasted = clip.getItemAt(0).coerceToText(this).toString()
                codeEditor.setText(pasted)
                Toast.makeText(this, "Pasted from Clipboard", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Clipboard empty", Toast.LENGTH_SHORT).show()
            }
        })

        topBar.addView(makeActionBtn("APPLY", "#004D40", "#00FFCC") {
            val newCode = codeEditor.text.toString()
            liveFile.writeText(newCode)
            renderHtml(newCode)
            codeDrawer.visibility = View.GONE
            Toast.makeText(this, "VAL Updated Live", Toast.LENGTH_SHORT).show()
        })

        topBar.addView(makeActionBtn("RESET", "#4A1010", "#FF6E6E") {
            val safe = defaultStarterHtml()
            liveFile.writeText(safe)
            codeEditor.setText(safe)
            renderHtml(safe)
            Toast.makeText(this, "Safe Mode Restored", Toast.LENGTH_SHORT).show()
        })

        topBar.addView(makeActionBtn("X", "#1E2630", "#FFFFFF") {
            codeDrawer.visibility = View.GONE
        })

        drawer.addView(topBar)

        // Monospace Code Editor
        codeEditor = EditText(this).apply {
            setBackgroundColor(Color.parseColor("#04070B"))
            setTextColor(Color.parseColor("#D6F8FF"))
            setHintTextColor(Color.parseColor("#557080"))
            hint = "Paste or edit VAL HTML/CSS/JS code here..."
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

    private fun makeActionBtn(label: String, bgHex: String, textHex: String, onClick: () -> Unit): Button {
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
            ).apply { marginStart = dp(6) }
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

    private fun toggleDrawer() {
        codeDrawer.visibility = if (codeDrawer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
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
  .top { display: flex; justify-content: space-between; align-items: center; border-bottom: 1px solid #00ffcc44; padding-bottom: 14px; }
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
    <div class="title">VAL OS // LIVE SHELL</div>
    <div class="stats" id="stats">BOOTING...</div>
  </div>
  <div class="controls">
    <button class="btn" onclick="VAL.openSettings('app_info')">ALLOW RESTRICTED</button>
    <button class="btn" onclick="VAL.openSettings('home')">SET DEFAULT HOME</button>
    <button class="btn" onclick="VAL.openSettings('overlay')">OVERLAY</button>
    <button class="btn" onclick="VAL.openSettings('storage')">ALL FILES</button>
    <button class="btn" onclick="VAL.speak('VAL Live Shell Online')">TEST VOICE</button>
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
