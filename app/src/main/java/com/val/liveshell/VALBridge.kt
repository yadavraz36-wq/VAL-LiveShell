package com.`val`.liveshell


import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.webkit.JavascriptInterface
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class VALBridge(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val modulesDir = File(context.filesDir, "val_modules").apply { mkdirs() }
    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
            }
        }
    }

    // 1. APPS ENGINE
    @JavascriptInterface
    fun getInstalledApps(): String {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val list = pm.queryIntentActivities(intent, 0)
            .sortedBy { it.loadLabel(pm).toString().lowercase() }

        val arr = JSONArray()
        for (info in list) {
            val obj = JSONObject()
            obj.put("name", info.loadLabel(pm).toString())
            obj.put("pkg", info.activityInfo.packageName)
            arr.put(obj)
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun launchApp(packageName: String): Boolean {
        return try {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                mainHandler.post { context.startActivity(launchIntent) }
                true
            } else false
        } catch (e: Exception) {
            false
        }
    }

    // 2. STORAGE ENGINE (BGMI-Style Modules)
    @JavascriptInterface
    fun saveFile(name: String, content: String): Boolean {
        return try {
            val safeName = File(name).name
            File(modulesDir, safeName).writeText(content)
            true
        } catch (e: Exception) {
            false
        }
    }

    @JavascriptInterface
    fun readFile(name: String): String {
        return try {
            val safeName = File(name).name
            val file = File(modulesDir, safeName)
            if (file.exists()) file.readText() else ""
        } catch (e: Exception) {
            ""
        }
    }

    @JavascriptInterface
    fun listFiles(): String {
        val arr = JSONArray()
        modulesDir.listFiles()?.forEach { arr.put(it.name) }
        return arr.toString()
    }

    // 3. CORS-FREE HTTP ENGINE (Web Agent & AI APIs)
    @JavascriptInterface
    fun httpGet(urlString: String): String {
        return try {
            val conn = URL(urlString).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android 14; Mobile) VAL-OS/1.0")
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            stream?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (e: Exception) {
            "ERROR: ${e.message}"
        }
    }

    @JavascriptInterface
    fun httpPost(urlString: String, body: String, headersJson: String): String {
        return try {
            val conn = URL(urlString).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.setRequestProperty("Content-Type", "application/json")
            if (headersJson.isNotBlank()) {
                val headers = JSONObject(headersJson)
                val keys = headers.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    conn.setRequestProperty(key, headers.getString(key))
                }
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            stream?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (e: Exception) {
            "ERROR: ${e.message}"
        }
    }

    // 4. DEVICE & PERMISSIONS ENGINE
    @JavascriptInterface
    fun getBatteryLevel(): Int {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        return if (level >= 0 && scale > 0) (level * 100) / scale else -1
    }

    @JavascriptInterface
    fun getDeviceInfo(): String {
        val obj = JSONObject()
        obj.put("model", Build.MODEL)
        obj.put("brand", Build.BRAND)
        obj.put("android", Build.VERSION.RELEASE)
        obj.put("sdk", Build.VERSION.SDK_INT)
        obj.put("battery", getBatteryLevel())
        return obj.toString()
    }

    @JavascriptInterface
    fun vibrate(ms: Long) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(ms.coerceIn(10, 1000), VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
    }

    @JavascriptInterface
    fun openSettings(type: String) {
        mainHandler.post {
            try {
                val pkgUri = Uri.parse("package:${context.packageName}")
                val intent = when (type.lowercase()) {
                    "app_info" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
                    "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
                    "storage" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkgUri)
                    } else {
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
                    }
                    "write_settings" -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkgUri)
                    "usage" -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                    "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    "battery" -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    "home" -> Intent(Settings.ACTION_HOME_SETTINGS)
                    else -> Intent(Settings.ACTION_SETTINGS)
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (e: Exception) {
                toast("Cannot open settings: ${e.message}")
            }
        }
    }

    // 5. VOICE & SYSTEM UTILS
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
        mainHandler.post {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    @JavascriptInterface
    fun copyToClipboard(text: String) {
        mainHandler.post {
            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("VAL", text))
            Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
        }
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
    }
}
