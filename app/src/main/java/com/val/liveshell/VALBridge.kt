package com.`val`.liveshell

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.webkit.JavascriptInterface
import android.widget.Toast
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

class VALBridge(
    private val context: Context,
    private val brain: LocalBrainManager,
    private val db: VALDatabase,
    private val onApplyLiveHtml: (String) -> Boolean,
    private val onEvalJs: (String) -> Unit
) {
    private var tts: TextToSpeech? = null
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
            }
        }
    }

    private fun getModulesDir(): File {
        val dir = if (Environment.isExternalStorageManager()) {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "VAL_OS/val_modules")
        } else {
            File(context.filesDir, "val_modules")
        }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    // ==================== 1. SELF-EVOLUTION ====================
    @JavascriptInterface
    fun applyLiveHtml(code: String): Boolean {
        return onApplyLiveHtml(code)
    }

    // ==================== 2. LOCAL AI ENGINE (llama.cpp) ====================
    @JavascriptInterface
    fun listModels(): String = brain.listModels()

    @JavascriptInterface
    fun getBrainStatus(): String = brain.getBrainStatus()

    @JavascriptInterface
    fun loadModel(filename: String, ctxSize: Int, threads: Int, autoSleepMin: Int): String {
        return brain.loadModel(filename, ctxSize, threads, autoSleepMin)
    }

    @JavascriptInterface
    fun unloadModel(): String = brain.unloadModel()

    @JavascriptInterface
    fun downloadModel(url: String, filename: String): String {
        brain.downloadModel(url, filename) { status ->
            val safe = status.replace("'", "\\'")
            onEvalJs("window.dispatchEvent(new CustomEvent('val:model_download',{detail:'$safe'}));")
        }
        return "STARTED"
    }

    // ==================== 3. SQLITE WAL DATABASE ====================
    @JavascriptInterface
    fun dbExec(dbName: String, sql: String): String = db.exec(dbName, sql)

    @JavascriptInterface
    fun dbQuery(dbName: String, sql: String): String = db.query(dbName, sql)

    // ==================== 4. GHOST-HANDS (ACCESSIBILITY) ====================
    @JavascriptInterface
    fun isAccessibilityEnabled(): Boolean = VALAccessibilityService.instance != null

    @JavascriptInterface
    fun tap(x: Float, y: Float): Boolean = VALAccessibilityService.instance?.tap(x, y) ?: false

    @JavascriptInterface
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        return VALAccessibilityService.instance?.swipe(x1, y1, x2, y2, durationMs) ?: false
    }

    @JavascriptInterface
    fun inputText(text: String): Boolean = VALAccessibilityService.instance?.inputText(text) ?: false

    @JavascriptInterface
    fun globalNav(action: String): Boolean = VALAccessibilityService.instance?.globalNav(action) ?: false

    @JavascriptInterface
    fun dumpUiTree(maxNodes: Int): String = VALAccessibilityService.instance?.dumpUiTree(maxNodes) ?: "[]"

    // ==================== 5. APPS & FREEFORM FLOATING LAUNCH ====================
    @JavascriptInterface
    fun getInstalledApps(): String {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
        val arr = JSONArray()
        for (ri in apps) {
            val obj = JSONObject()
            obj.put("name", ri.loadLabel(pm).toString())
            obj.put("pkg", ri.activityInfo.packageName)
            arr.put(obj)
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun launchApp(pkg: String): Boolean {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    @JavascriptInterface
    fun launchAppFloating(pkg: String, x: Int, y: Int, width: Int, height: Int): Boolean {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
            val opts = ActivityOptions.makeBasic().setLaunchBounds(Rect(x, y, x + width, y + height))
            context.startActivity(intent, opts.toBundle())
            true
        } catch (e: Exception) {
            launchApp(pkg)
        }
    }

    // ==================== 6. MODULE STORAGE ====================
    @JavascriptInterface
    fun saveFile(name: String, content: String): Boolean {
        return try {
            val safeName = name.replace(Regex("[^a-zA-Z0-9_.-]"), "_")
            File(getModulesDir(), safeName).writeText(content)
            true
        } catch (e: Exception) {
            false
        }
    }

    @JavascriptInterface
    fun readFile(name: String): String {
        return try {
            val safeName = name.replace(Regex("[^a-zA-Z0-9_.-]"), "_")
            val f = File(getModulesDir(), safeName)
            if (f.exists()) f.readText() else ""
        } catch (e: Exception) {
            ""
        }
    }

    @JavascriptInterface
    fun listFiles(): String {
        val arr = JSONArray()
        getModulesDir().listFiles()?.forEach { if (it.isFile) arr.put(it.name) }
        return arr.toString()
    }

    // ==================== 7. CORS-FREE HTTP ====================
    @JavascriptInterface
    fun httpGet(url: String): String {
        return try {
            val req = Request.Builder().url(url).get().build()
            httpClient.newCall(req).execute().use { resp -> resp.body?.string() ?: "" }
        } catch (e: Exception) {
            "ERROR: ${e.message}"
        }
    }

    @JavascriptInterface
    fun httpPost(url: String, body: String, headersJson: String): String {
        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            if (headersJson.isNotBlank()) {
                val obj = JSONObject(headersJson)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    reqBuilder.addHeader(k, obj.optString(k))
                }
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp -> resp.body?.string() ?: "" }
        } catch (e: Exception) {
            "ERROR: ${e.message}"
        }
    }

    // ==================== 8. TELEMETRY, DEVICE & SETTINGS ====================
    @JavascriptInterface
    fun getBatteryLevel(): Int {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    @JavascriptInterface
    fun getDeviceInfo(): String {
        return JSONObject().apply {
            put("model", Build.MODEL)
            put("brand", Build.BRAND)
            put("android", Build.VERSION.RELEASE)
            put("sdk", Build.VERSION.SDK_INT)
            put("battery", getBatteryLevel())
        }.toString()
    }

    @JavascriptInterface
    fun getSystemStats(): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val stat = StatFs(Environment.getDataDirectory().path)
        val freeGb = (stat.availableBytes / (1024.0 * 1024.0 * 1024.0))
        return JSONObject().apply {
            put("battery", getBatteryLevel())
            put("freeRamMb", mi.availMem / (1024 * 1024))
            put("totalRamMb", mi.totalMem / (1024 * 1024))
            put("freeStorageGb", String.format(Locale.US, "%.1f", freeGb))
            put("coreService", VALCoreService.isRunning)
            put("accessibility", VALAccessibilityService.instance != null)
        }.toString()
    }

    @JavascriptInterface
    fun vibrate(ms: Long) {
        runCatching {
            val v = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            v.vibrate(VibrationEffect.createOneShot(ms.coerceIn(10, 1000), VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    @JavascriptInterface
    fun openSettings(type: String) {
        val intent = when (type.lowercase()) {
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
            "storage" -> Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
            "write_settings" -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
            "battery" -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            "home" -> Intent(Settings.ACTION_HOME_SETTINGS)
            "app_info" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            else -> Intent(Settings.ACTION_SETTINGS)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    // ==================== 9. VOICE & UTILS ====================
    @JavascriptInterface
    fun speak(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "val_tts")
    }

    @JavascriptInterface
    fun stopSpeaking() {
        tts?.stop()
    }

    @JavascriptInterface
    fun toast(msg: String) {
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    @JavascriptInterface
    fun copyToClipboard(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("VAL", text))
    }

    fun shutdown() {
        runCatching { tts?.stop(); tts?.shutdown() }
    }
}
