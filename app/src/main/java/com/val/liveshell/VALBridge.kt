package com.`val`.liveshell

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.webkit.JavascriptInterface
import android.widget.Toast
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VALBridge(
    private val context: Context,
    private val brain: LocalBrainManager,
    private val db: VALDatabase,
    private val wsManager: VALWebSocketManager,
    private val voiceEngine: VALVoiceEngine,
    private val radarEngine: VALRadarEngine,
    private val screenVision: VALScreenVision,
    private val alarmScheduler: VALAlarmScheduler,
    private val overlayManager: VALOverlayManager,
    private val sensorEngine: VALSensorEngine,
    private val onApplyLiveHtml: (String) -> Boolean,
    private val onBootOk: () -> Unit,
    private val onEvalJs: (String) -> Unit,
    private val onDispatchEvent: (String, String) -> Unit,
    private val onAgentAction: (String, String, String) -> String,
    private val onRequestScreenCapture: () -> Boolean,
    private val onAuthenticate: (String, String) -> Unit,
    private val onGetLastShare: () -> String
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val asyncPool = Executors.newCachedThreadPool()
    private var tts: TextToSpeech? = null
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val captureProvider: () -> String = {
        if (screenVision.isReady()) {
            runCatching { screenVision.captureBase64(0f, 0f, 1f, 1f, 70) }.getOrDefault("")
        } else {
            ""
        }
    }

    private val geminiResultHandler: (String) -> Unit = { payload ->
        onDispatchEvent("val:gemini_command", payload)
    }

    // VAL OS v5.0 live event relays to WebView UI
    private val v5DecisionHandler: (String) -> Unit = { payload ->
        onDispatchEvent("val:v5_decision", payload)
    }

    private val v5ChallengerHandler: (String) -> Unit = { payload ->
        onDispatchEvent("val:v5_challenger", payload)
    }

    private val v5RoundSettledHandler: (String) -> Unit = { payload ->
        onDispatchEvent("val:v5_round_settled", payload)
    }

    private val v5KeepAwakeHandler: (String) -> Unit = { payload ->
        onDispatchEvent("val:v5_keepawake", payload)
    }

    private val v5WarningHandler: (String) -> Unit = { payload ->
        onDispatchEvent("val:v5_warning", payload)
    }

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
            }
        }
        VALCoreService.screenCaptureProvider = captureProvider
        VALCoreService.onGeminiCommandResult = geminiResultHandler
        VALCoreService.onV5Decision = v5DecisionHandler
        VALCoreService.onV5ChallengerCall = v5ChallengerHandler
        VALCoreService.onV5RoundSettled = v5RoundSettledHandler
        VALCoreService.onV5KeepAwake = v5KeepAwakeHandler
        VALCoreService.onV5Warning = v5WarningHandler
    }

    private fun getModulesDir(): File {
        val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "VAL_OS/val_modules")
        } else {
            File(context.filesDir, "val_modules")
        }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun safeName(name: String): String = name.replace(Regex("[^a-zA-Z0-9_.-]"), "_")

    private fun bytesToSha256(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    // ==================== 1. SELF-EVOLUTION & BOOT WATCHDOG ====================
    @JavascriptInterface
    fun applyLiveHtml(code: String): Boolean = onApplyLiveHtml(code)

    @JavascriptInterface
    fun notifyBootOk() = onBootOk()

    @JavascriptInterface
    fun getLastSharedIntent(): String = onGetLastShare()

    // ==================== 2. LOCAL AI ENGINE (llama.cpp) ====================
    @JavascriptInterface
    fun listModels(): String = brain.listModels()

    @JavascriptInterface
    fun getBrainStatus(): String = brain.getBrainStatus()

    @JavascriptInterface
    fun isBrainReady(): Boolean = brain.isReady()

    @JavascriptInterface
    fun getBrainLogs(maxLines: Int): String = brain.getLastLogs(maxLines)

    @JavascriptInterface
    fun touchBrain(autoSleepMin: Int): Boolean {
        brain.touchActivity(autoSleepMin)
        return true
    }

    @JavascriptInterface
    fun loadModel(filename: String, ctxSize: Int, threads: Int, autoSleepMin: Int): String {
        return brain.loadModel(filename, ctxSize, threads, autoSleepMin)
    }

    @JavascriptInterface
    fun unloadModel(): String = brain.unloadModel()

    @JavascriptInterface
    fun askLocalBrain(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        temperature: Double
    ): String {
        return brain.askLocal(systemPrompt, userPrompt, maxTokens, temperature)
    }

    @JavascriptInterface
    fun askLocalBrainAsync(
        reqId: String,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        temperature: Double
    ): String {
        brain.askLocalAsync(reqId, systemPrompt, userPrompt, maxTokens, temperature) { resJson ->
            onDispatchEvent("val:local_brain_result", resJson)
        }
        return "STARTED"
    }

    @JavascriptInterface
    fun downloadModel(url: String, filename: String): String {
        brain.downloadModel(url, filename) { status ->
            val q = JSONObject.quote(status)
            onEvalJs("window.dispatchEvent(new CustomEvent('val:model_download',{detail:$q}));")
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

    @JavascriptInterface
    fun tapNodeByText(query: String, exact: Boolean): Boolean {
        return VALAccessibilityService.instance?.tapNodeByText(query, exact) ?: false
    }

    @JavascriptInterface
    fun predikScanScreenNow(allowSelf: Boolean): String {
        return VALAccessibilityService.instance?.scanPredikNow(allowSelf)
            ?: """{"detected":false,"error":"ACCESSIBILITY_OFF"}"""
    }

    @JavascriptInterface
    fun predikGetLastDomState(): String {
        return VALAccessibilityService.instance?.getLastPredikStateJson() ?: "{}"
    }

    @JavascriptInterface
    fun predikGetLastV5Meta(): String {
        return VALAccessibilityService.instance?.getLastV5PredikMetaJson() ?: "{}"
    }

    @JavascriptInterface
    fun predikSetAutoObserve(enabled: Boolean): String {
        return VALCoreService.setAccessibilityObserveEnabled(enabled)
    }

    @JavascriptInterface
    fun predikIsAutoObserveEnabled(): Boolean = VALAccessibilityService.isAutoObserveEnabled()

    @JavascriptInterface
    fun predikAddObservedPackage(pkg: String): String = VALCoreService.addObservedPackage(pkg)

    // ==================== 5. NOTIFICATION BRAIN ====================
    @JavascriptInterface
    fun isNotificationAccessEnabled(): Boolean = VALNotificationService.instance != null

    @JavascriptInterface
    fun getRecentNotifications(): String = VALNotificationService.getRecentJson()

    @JavascriptInterface
    fun replyNotification(key: String, text: String): Boolean {
        return VALNotificationService.instance?.replyTo(key, text) ?: false
    }

    @JavascriptInterface
    fun dismissNotification(key: String): Boolean {
        return VALNotificationService.instance?.dismiss(key) ?: false
    }

    // ==================== 6. SYSTEM-WIDE FLOATING OVERLAY ====================
    @JavascriptInterface
    fun showOverlay(text: String, x: Int, y: Int, bgHex: String, textHex: String): String {
        return overlayManager.show(text, x, y, bgHex, textHex)
    }

    @JavascriptInterface
    fun updateOverlay(text: String): Boolean = overlayManager.updateText(text)

    @JavascriptInterface
    fun hideOverlay(): Boolean = overlayManager.hide()

    @JavascriptInterface
    fun isOverlayShowing(): Boolean = overlayManager.isShowing()

    // ==================== 7. EXACT ALARMS, SENSORS & TORCH ====================
    @JavascriptInterface
    fun scheduleAlarm(id: String, triggerAtMillis: Long, payload: String): String {
        return alarmScheduler.scheduleExact(id, triggerAtMillis, payload)
    }

    @JavascriptInterface
    fun cancelAlarm(id: String): Boolean = alarmScheduler.cancel(id)

    @JavascriptInterface
    fun startSensor(typeName: String, intervalMs: Int): Boolean = sensorEngine.startSensor(typeName, intervalMs)

    @JavascriptInterface
    fun stopSensors(): Boolean {
        sensorEngine.stopAll()
        return true
    }

    @JavascriptInterface
    fun setTorch(enabled: Boolean): Boolean = sensorEngine.setTorch(enabled)

    // ==================== 8. MULTI-TAB FLOATING WEB AGENT ====================
    @JavascriptInterface
    fun agentOpen(tabId: String, url: String): Boolean = onAgentAction("open", tabId, url) == "OK"

    @JavascriptInterface
    fun agentEvalJs(tabId: String, js: String): String = onAgentAction("eval", tabId, js)

    @JavascriptInterface
    fun agentShow(tabId: String, x: Int, y: Int, width: Int, height: Int): Boolean {
        return onAgentAction("show", tabId, "$x,$y,$width,$height") == "OK"
    }

    @JavascriptInterface
    fun agentHide(tabId: String): Boolean = onAgentAction("hide", tabId, "") == "OK"

    @JavascriptInterface
    fun agentClose(tabId: String): Boolean = onAgentAction("close", tabId, "") == "OK"

    @JavascriptInterface
    fun agentList(): String = onAgentAction("list", "", "")

    // ==================== 9. SCREEN VISION & CROP/ZOOM ====================
    @JavascriptInterface
    fun requestScreenCapture(): Boolean = onRequestScreenCapture()

    @JavascriptInterface
    fun isScreenCaptureReady(): Boolean = screenVision.isReady()

    @JavascriptInterface
    fun captureScreen(cropX: Float, cropY: Float, cropW: Float, cropH: Float, quality: Int): String {
        return screenVision.captureBase64(cropX, cropY, cropW, cropH, quality)
    }

    @JavascriptInterface
    fun stopScreenCapture(): Boolean {
        screenVision.release()
        return true
    }

    // ==================== 10. NATIVE WEBSOCKET ====================
    @JavascriptInterface
    fun wsConnect(id: String, url: String): Boolean = wsManager.connect(id, url)

    @JavascriptInterface
    fun wsSend(id: String, msg: String): Boolean = wsManager.send(id, msg)

    @JavascriptInterface
    fun wsClose(id: String): Boolean = wsManager.close(id)

    // ==================== 11. PRO VOICE, RMS & 48KHZ WAV ====================
    @JavascriptInterface
    fun startListening(lang: String) = voiceEngine.startListening(lang.ifBlank { "hi-IN" })

    @JavascriptInterface
    fun stopListening() = voiceEngine.stopListening()

    @JavascriptInterface
    fun startWavRecording(filename: String): String = voiceEngine.startWavRecording(filename)

    @JavascriptInterface
    fun stopWavRecording(): String = voiceEngine.stopWavRecording()

    @JavascriptInterface
    fun speak(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "val_tts")
    }

    @JavascriptInterface
    fun stopSpeaking() {
        tts?.stop()
    }

    // ==================== 12. WI-FI LAN & UDP RADAR ====================
    @JavascriptInterface
    fun getNetworkIps(): String = radarEngine.getNetworkIps().toString()

    @JavascriptInterface
    fun scanLanDevices(): String {
        radarEngine.scanLanDevices()
        return "STARTED"
    }

    @JavascriptInterface
    fun startUdpRadar(port: Int): Boolean = radarEngine.startUdpListener(port)

    @JavascriptInterface
    fun stopUdpRadar(): Boolean {
        radarEngine.stopUdpListener()
        return true
    }

    // ==================== 13. SECURITY, SYSTEM CONTROL & TERMUX ====================
    @JavascriptInterface
    fun authenticate(title: String, subtitle: String) {
        onAuthenticate(title.ifBlank { "VAL OS Security" }, subtitle.ifBlank { "Verify identity" })
    }

    @JavascriptInterface
    fun getBrightness(): Int {
        return runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(-1)
    }

    @JavascriptInterface
    fun setBrightness(level: Int): Boolean {
        return try {
            if (!Settings.System.canWrite(context)) return false
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                level.coerceIn(1, 255)
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun resolveAudioStream(streamType: String): Int {
        return when (streamType.lowercase(Locale.US)) {
            "ring" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notification", "notif" -> AudioManager.STREAM_NOTIFICATION
            "call" -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
    }

    @JavascriptInterface
    fun getVolume(streamType: String): Int {
        return runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val stream = resolveAudioStream(streamType)
            val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
            ((am.getStreamVolume(stream) * 100f) / max).toInt()
        }.getOrDefault(-1)
    }

    @JavascriptInterface
    fun setVolume(streamType: String, percent: Int): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val stream = resolveAudioStream(streamType)
            val max = am.getStreamMaxVolume(stream)
            val target = ((percent.coerceIn(0, 100) / 100f) * max).toInt()
            am.setStreamVolume(stream, target, 0)
            true
        } catch (e: Exception) {
            false
        }
    }

    @JavascriptInterface
    fun runTermuxCommand(cmdPath: String, argsJson: String, workDir: String, background: Boolean): String {
        return try {
            val intent = Intent("com.termux.RUN_COMMAND").apply {
                setClassName("com.termux", "com.termux.app.RunCommandService")
                putExtra("com.termux.RUN_COMMAND_PATH", cmdPath)
                if (argsJson.isNotBlank()) {
                    val arr = JSONArray(argsJson)
                    val args = Array(arr.length()) { i -> arr.optString(i) }
                    putExtra("com.termux.RUN_COMMAND_ARGUMENTS", args)
                }
                if (workDir.isNotBlank()) putExtra("com.termux.RUN_COMMAND_WORKDIR", workDir)
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", background)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
            "OK: Sent to Termux"
        } catch (e: Exception) {
            "ERROR: ${e.message}"
        }
    }

    // ==================== 14. APPS & FREEFORM FLOATING LAUNCH ====================
    @JavascriptInterface
    fun getInstalledApps(): String {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
        val arr = JSONArray()
        for (ri in apps) {
            arr.put(JSONObject().apply {
                put("name", ri.loadLabel(pm).toString())
                put("pkg", ri.activityInfo.packageName)
            })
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

    // ==================== 15. MODULE VAULT + FULL STORAGE (BINARY/BASE64) ====================
    @JavascriptInterface
    fun saveFile(name: String, content: String): Boolean {
        return runCatching { File(getModulesDir(), safeName(name)).writeText(content); true }.getOrDefault(false)
    }

    @JavascriptInterface
    fun readFile(name: String): String {
        return runCatching {
            val f = File(getModulesDir(), safeName(name))
            if (f.exists()) f.readText() else ""
        }.getOrDefault("")
    }

    @JavascriptInterface
    fun deleteFile(name: String): Boolean {
        return runCatching { File(getModulesDir(), safeName(name)).delete() }.getOrDefault(false)
    }

    @JavascriptInterface
    fun listFiles(): String {
        val arr = JSONArray()
        getModulesDir().listFiles()?.forEach { if (it.isFile) arr.put(it.name) }
        return arr.toString()
    }

    @JavascriptInterface
    fun getExternalStorageRoot(): String = Environment.getExternalStorageDirectory().absolutePath

    @JavascriptInterface
    fun listDir(absPath: String): String {
        return try {
            val dir = File(absPath)
            val arr = JSONArray()
            dir.listFiles()?.forEach { f ->
                arr.put(JSONObject().apply {
                    put("name", f.name)
                    put("path", f.absolutePath)
                    put("isDir", f.isDirectory)
                    put("size", if (f.isFile) f.length() else 0L)
                })
            }
            arr.toString()
        } catch (e: Exception) {
            "[]"
        }
    }

    @JavascriptInterface
    fun readTextPath(absPath: String): String {
        return runCatching {
            val f = File(absPath)
            if (f.exists() && f.isFile) f.readText() else ""
        }.getOrDefault("")
    }

    @JavascriptInterface
    fun writeTextPath(absPath: String, content: String): Boolean {
        return runCatching {
            val f = File(absPath)
            f.parentFile?.mkdirs()
            f.writeText(content)
            true
        }.getOrDefault(false)
    }

    @JavascriptInterface
    fun readBase64Path(absPath: String): String {
        return runCatching {
            val f = File(absPath)
            if (f.exists() && f.isFile) Base64.encodeToString(f.readBytes(), Base64.NO_WRAP) else ""
        }.getOrDefault("")
    }

    @JavascriptInterface
    fun writeBase64Path(absPath: String, base64Data: String): Boolean {
        return runCatching {
            val f = File(absPath)
            f.parentFile?.mkdirs()
            f.writeBytes(Base64.decode(base64Data, Base64.DEFAULT))
            true
        }.getOrDefault(false)
    }

    @JavascriptInterface
    fun deletePath(absPath: String): Boolean = runCatching { File(absPath).deleteRecursively() }.getOrDefault(false)

    @JavascriptInterface
    fun mkdirPath(absPath: String): Boolean = runCatching { File(absPath).mkdirs() }.getOrDefault(false)

    @JavascriptInterface
    fun sha256(text: String): String = bytesToSha256(text.toByteArray(Charsets.UTF_8))

    @JavascriptInterface
    fun fileSha256(name: String): String {
        return runCatching {
            val f = File(getModulesDir(), safeName(name))
            if (f.exists()) bytesToSha256(f.readBytes()) else ""
        }.getOrDefault("")
    }

    // ==================== 16. CORS-FREE HTTP (SYNC + NON-BLOCKING ASYNC) ====================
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

    @JavascriptInterface
    fun httpAsync(reqId: String, method: String, url: String, body: String, headersJson: String): String {
        asyncPool.execute {
            try {
                val rb = Request.Builder().url(url)
                if (headersJson.isNotBlank()) {
                    val obj = JSONObject(headersJson)
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        rb.addHeader(k, obj.optString(k))
                    }
                }
                val m = method.uppercase(Locale.US)
                if (m == "POST" || m == "PUT" || m == "PATCH") {
                    rb.method(m, body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                } else {
                    rb.method(m.ifBlank { "GET" }, null)
                }
                httpClient.newCall(rb.build()).execute().use { resp ->
                    val payload = JSONObject().apply {
                        put("id", reqId)
                        put("code", resp.code)
                        put("ok", resp.isSuccessful)
                        put("body", resp.body?.string() ?: "")
                    }.toString()
                    onDispatchEvent("val:http_result", payload)
                }
            } catch (e: Exception) {
                val payload = JSONObject().apply {
                    put("id", reqId)
                    put("code", -1)
                    put("ok", false)
                    put("error", e.message ?: "error")
                }.toString()
                onDispatchEvent("val:http_result", payload)
            }
        }
        return "STARTED"
    }

    // ==================== 17. TELEMETRY, DEVICE & SETTINGS ====================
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
        val freeGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
        val bIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tempC = (bIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val voltageMv = bIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val ips = radarEngine.getNetworkIps()
        val brainObj = runCatching { JSONObject(brain.getBrainStatus()) }.getOrDefault(JSONObject())
        val v5Dec = runCatching { JSONObject(VALCoreService.lastV5DecisionJson) }.getOrDefault(JSONObject())
        val v5Anchor = runCatching { JSONObject(VALCoreService.lastV5AnchorJson) }.getOrDefault(JSONObject())
        val v5Keep = runCatching { JSONObject(VALCoreService.lastV5KeepAwakeJson) }.getOrDefault(JSONObject())

        return JSONObject().apply {
            put("battery", getBatteryLevel())
            put("batteryTempC", tempC)
            put("batteryVoltageMv", voltageMv)
            put("freeRamMb", mi.availMem / (1024 * 1024))
            put("totalRamMb", mi.totalMem / (1024 * 1024))
            put("freeStorageGb", String.format(Locale.US, "%.1f", freeGb))
            put("lanIp", ips.optString("lanIp", ""))
            put("tailscaleIp", ips.optString("tailscaleIp", ""))
            put("coreService", VALCoreService.isRunning)
            put("predikLab", VALCoreService.predikLabEnabled)
            put("predikFeedRunning", VALCoreService.predikFeedRunning)
            put("predikFeedValid", VALCoreService.lastFeedValid)
            put("predikExtraVenues", VALCoreService.lastExtraVenuesConnected)
            put("settlePx", VALCoreService.lastSettlePrice)
            put("accessibility", VALAccessibilityService.instance != null)
            put("notifications", VALNotificationService.instance != null)
            put("overlay", overlayManager.isShowing())
            put("screenVision", screenVision.isReady())
            put("modelRunning", brainObj.optBoolean("running", false))
            put("modelReady", brainObj.optBoolean("ready", false))
            put("model", brainObj.optString("model", ""))
            put("v5Version", "5.0")
            put("v5Action", v5Dec.optString("action", ""))
            put("v5Mausam", v5Dec.optString("mausam", ""))
            put("v5Synced", v5Anchor.optBoolean("bothSynced", false))
            put("v5KeepAwake", v5Keep.optBoolean("active", false))
            put("v5AggrDetected", VALAccessibilityService.lastAggrWindowDetected)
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
        val intent = when (type.lowercase(Locale.US)) {
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "notification", "notifications" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "alarm", "alarms" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
            } else Intent(Settings.ACTION_SETTINGS)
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

    // ==================== 18. UTILS ====================
    @JavascriptInterface
    fun toast(msg: String) {
        mainHandler.post { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
    }

    @JavascriptInterface
    fun copyToClipboard(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("VAL", text))
    }

    // ==================== 19. PREDIK-LAB v3.5 (PRESERVED) ====================
    @JavascriptInterface
    fun predikGetStatus(): String = VALCoreService.getPredikStatusJson()

    @JavascriptInterface
    fun predikGetChartAndTape(
        max1s: Int,
        max5s: Int,
        maxTape: Int,
        maxLiqs: Int,
        minTapeUsd: Double,
        minLiqUsd: Double
    ): String {
        return VALCoreService.getPredikChartJson(max1s, max5s, maxTape, maxLiqs, minTapeUsd, minLiqUsd)
    }

    @JavascriptInterface
    fun predikGetRounds(limit: Int): String = VALCoreService.getPredikRoundsJson(limit.coerceIn(1, 500))

    @JavascriptInterface
    fun predikGetAnomalies(limit: Int): String = VALCoreService.getPredikAnomaliesJson(limit.coerceIn(1, 300))

    @JavascriptInterface
    fun predikGetSnapshots(limit: Int): String = VALCoreService.getPredikSnapshotsJson(limit.coerceIn(1, 400))

    @JavascriptInterface
    fun predikGetForensics(limit: Int): String = VALCoreService.getPredikForensicsJson(limit.coerceIn(1, 200))

    @JavascriptInterface
    fun predikGetFormula(): String = VALCoreService.getActiveFormulaJson()

    @JavascriptInterface
    fun predikApplyFormula(rawJson: String): String = VALCoreService.applyFormulaJson(rawJson)

    @JavascriptInterface
    fun predikReloadFormula(): String = VALCoreService.reloadFormulaFromDisk()

    @JavascriptInterface
    fun predikRollbackFormula(): String = VALCoreService.rollbackFormula()

    @JavascriptInterface
    fun predikPromoteCandidate(formulaId: String): String = VALCoreService.promoteFormulaCandidate(formulaId)

    @JavascriptInterface
    fun predikSetGeminiConfig(apiKey: String, model: String): String {
        return VALCoreService.setGeminiConfig(apiKey, model.ifBlank { null })
    }

    @JavascriptInterface
    fun predikClearGeminiKey(): String = VALCoreService.clearGeminiKey()

    @JavascriptInterface
    fun predikTriggerGeminiReview(): String = VALCoreService.triggerGeminiReview()

    @JavascriptInterface
    fun predikTriggerGeminiReviewWithSnap(attachLossSnapBase64: String): String {
        return VALCoreService.triggerGeminiReviewWithSnap(attachLossSnapBase64)
    }

    @JavascriptInterface
    fun predikAskGemini(prompt: String, imageBase64: String, attachLatestLossSnap: Boolean): String {
        return VALCoreService.askGeminiCommand(prompt, imageBase64, attachLatestLossSnap)
    }

    @JavascriptInterface
    fun predikApplyLastGeminiAction(): String = VALCoreService.applyLastGeminiAction()

    @JavascriptInterface
    fun predikDismissLastGeminiAction(): String = VALCoreService.dismissLastGeminiAction()

    @JavascriptInterface
    fun predikListHotModules(): String = VALCoreService.listHotModulesJson()

    @JavascriptInterface
    fun predikReadHotModule(name: String): String = VALCoreService.readHotModule(name)

    @JavascriptInterface
    fun predikSaveHotModule(name: String, content: String): String {
        return VALCoreService.saveHotModule(name, content)
    }

    @JavascriptInterface
    fun predikRollbackHotModule(name: String): String = VALCoreService.rollbackHotModule(name)

    @JavascriptInterface
    fun predikGetUiCards(): String = VALCoreService.getUiCardsJson()

    @JavascriptInterface
    fun predikSaveForensicSnapshot(
        roundId: String,
        eventType: String,
        imageBase64: String,
        summary: String,
        actualDir: String,
        signalDir: String,
        isWin: Int,
        useScreenCaptureIfEmpty: Boolean
    ): String {
        return VALCoreService.saveForensicSnapshot(
            roundId = roundId,
            eventType = eventType,
            imageBase64 = imageBase64,
            summary = summary,
            actualDir = actualDir,
            signalDir = signalDir,
            isWin = isWin,
            useScreenCaptureIfEmpty = useScreenCaptureIfEmpty
        )
    }

    @JavascriptInterface
    fun predikUpdateObservation(
        price: Double,
        phase: String,
        remainingMs: Long,
        poolUp: Double,
        poolDown: Double,
        roundId: String
    ): Boolean {
        VALCoreService.updatePredikObservation(price, phase, remainingMs, poolUp, poolDown, roundId)
        return VALCoreService.instance != null
    }

    @JavascriptInterface
    fun predikUpdateObservationFull(
        price: Double,
        phase: String,
        remainingMs: Long,
        poolUp: Double,
        poolDown: Double,
        roundId: String,
        multUp: Double,
        multDown: Double,
        recentOutcomes: String,
        targetPrice: Double
    ): Boolean {
        VALCoreService.updatePredikObservationFull(
            price = price,
            phase = phase,
            remainingMs = remainingMs,
            poolUp = poolUp,
            poolDown = poolDown,
            roundId = roundId,
            multUp = multUp,
            multDown = multDown,
            recentOutcomes = recentOutcomes,
            targetPrice = targetPrice
        )
        return VALCoreService.instance != null
    }

    @JavascriptInterface
    fun predikSetSettleVenue(venueKey: String): String = VALCoreService.updateFeedVenue(venueKey)

    @JavascriptInterface
    fun predikSetTapeThresholds(tapeMinUsd: Double, liqMinUsd: Double, bigTradeUsd: Double): String {
        return VALCoreService.updateFeedTapeThresholds(tapeMinUsd, liqMinUsd, bigTradeUsd)
    }

    @JavascriptInterface
    fun predikSetExtraVenuesEnabled(enabled: Boolean): String {
        return VALCoreService.setExtraVenuesEnabled(enabled)
    }

    @JavascriptInterface
    fun predikSetAutoSnapOnLock(enabled: Boolean): String {
        return VALCoreService.setAutoSnapOnLock(enabled)
    }

    @JavascriptInterface
    fun predikResetSession(): String = VALCoreService.resetPredikSession()

    @JavascriptInterface
    fun predikSetActive(enabled: Boolean): String {
        if (VALCoreService.instance != null) {
            return VALCoreService.setPredikLabActive(enabled)
        }
        if (enabled) {
            runCatching {
                val intent = Intent(context, VALCoreService::class.java).apply {
                    action = VALCoreService.ACTION_PREDIK_START
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
            return """{"ok":true,"starting":true}"""
        }
        return """{"ok":false,"error":"SERVICE_STOPPED"}"""
    }

    // ==================== 20. VAL OS v5.0 (CONTROL, ARCHIVE, KEEPAWAKE, CHALLENGER) ====================
    @JavascriptInterface
    fun predikUpdateObservationV5(
        price: Double,
        phase: String,
        remainingMs: Long,
        poolUp: Double,
        poolDown: Double,
        roundId: String,
        multUp: Double,
        multDown: Double,
        recentOutcomes: String,
        targetPrice: Double,
        tabSeconds: Int,
        synced: Boolean,
        lockEpochMs: Long,
        v5Phase: String,
        poolInr: Double,
        wrongTab: Boolean
    ): Boolean {
        VALCoreService.updatePredikObservationFull(
            price = price,
            phase = phase,
            remainingMs = remainingMs,
            poolUp = poolUp,
            poolDown = poolDown,
            roundId = roundId,
            multUp = multUp,
            multDown = multDown,
            recentOutcomes = recentOutcomes,
            targetPrice = targetPrice,
            tabSeconds = tabSeconds,
            synced = synced,
            lockEpochMs = lockEpochMs,
            v5Phase = v5Phase,
            poolInr = poolInr,
            wrongTab = wrongTab
        )
        return VALCoreService.instance != null
    }

    @JavascriptInterface
    fun predikV5GetStatus(): String = VALCoreService.getV5StatusJson()

    @JavascriptInterface
    fun predikV5GetScoreboard(): String = VALCoreService.getV5ScoreboardJson()

    @JavascriptInterface
    fun predikV5GetChallenger(): String = VALCoreService.getV5ChallengerJson()

    @JavascriptInterface
    fun predikV5GetChallengerHistory(limit: Int): String {
        return VALCoreService.getV5ChallengerHistoryJson(limit.coerceIn(1, 1000))
    }

    @JavascriptInterface
    fun predikV5GetArchiveStatus(): String = VALCoreService.getV5ArchiveStatusJson()

    @JavascriptInterface
    fun predikV5GetArchivedRounds(limit: Int): String {
        return VALCoreService.getV5ArchivedRoundsJson(limit.coerceIn(1, 1000))
    }

    @JavascriptInterface
    fun predikV5GetKeepAwake(): String = VALCoreService.getV5KeepAwakeJson()

    @JavascriptInterface
    fun predikV5GetCaptureStats(): String = VALCoreService.getV5CaptureStatsJson()

    @JavascriptInterface
    fun predikV5GetRoundsByMausam(mausam: String, limit: Int): String {
        return VALCoreService.getV5RoundsByMausamJson(mausam, limit.coerceIn(1, 1000))
    }

    @JavascriptInterface
    fun predikV5GetStorageHealth(): String = VALCoreService.getV5StorageHealthJson()

    @JavascriptInterface
    fun predikV5SetPaused(paused: Boolean): String = VALCoreService.setV5Paused(paused)

    @JavascriptInterface
    fun predikV5TriggerKillSwitch(): String = VALCoreService.triggerV5KillSwitch()

    @JavascriptInterface
    fun predikV5ClearKillSwitch(): String = VALCoreService.clearV5KillSwitch()

    @JavascriptInterface
    fun predikV5SetKeepAwakeManual(enabled: Boolean): String {
        return VALCoreService.setV5KeepAwakeManual(enabled)
    }

    @JavascriptInterface
    fun predikV5SetGentleDim(enabled: Boolean, level: Float): String {
        val effLevel = if (level.isFinite() && level > 0f) {
            level
        } else {
            ScreenKeepAwakeManager.DEFAULT_DIM_BRIGHTNESS
        }
        return VALCoreService.setV5GentleDim(enabled, effLevel)
    }

    @JavascriptInterface
    fun predikV5SetScreenCaptureEnabled(enabled: Boolean): String {
        return VALCoreService.setV5ScreenCaptureEnabled(enabled)
    }

    @JavascriptInterface
    fun predikV5SetArchiveEnabled(enabled: Boolean): String {
        return VALCoreService.setV5ArchiveEnabled(enabled)
    }

    @JavascriptInterface
    fun predikV5SetSaveSplitFrame(enabled: Boolean): String {
        return VALCoreService.setV5SaveSplitFrame(enabled)
    }

    @JavascriptInterface
    fun predikV5SetArchiveIntervalMs(intervalMs: Long): String {
        return VALCoreService.setV5ArchiveIntervalMs(intervalMs)
    }

    @JavascriptInterface
    fun predikV5SetManualBounds(
        predikLeft: Float,
        predikTop: Float,
        predikRight: Float,
        predikBottom: Float,
        aggrLeft: Float,
        aggrTop: Float,
        aggrRight: Float,
        aggrBottom: Float
    ): String {
        return VALCoreService.setV5ManualBounds(
            predikLeft, predikTop, predikRight, predikBottom,
            aggrLeft, aggrTop, aggrRight, aggrBottom
        )
    }

    @JavascriptInterface
    fun predikV5ClearManualBounds(): String = VALCoreService.clearV5ManualBounds()

    @JavascriptInterface
    fun predikV5ForceRecalibrate(): String = VALCoreService.forceV5Recalibrate()

    @JavascriptInterface
    fun predikV5TriggerFrameCaptureNow(): String = VALCoreService.triggerV5FrameCaptureNow()

    @JavascriptInterface
    fun predikV5TriggerChallengerAudit(): String = VALCoreService.triggerV5ChallengerAudit()

    @JavascriptInterface
    fun predikV5ReloadNewsCalendar(): String = VALCoreService.reloadV5NewsCalendar()

    @JavascriptInterface
    fun predikV5SetNewsCalendarJson(rawJson: String): String {
        return VALCoreService.setV5NewsCalendarJson(rawJson)
    }

    @JavascriptInterface
    fun predikV5SetEdge80Achieved(achieved: Boolean): String {
        return VALCoreService.setV5Edge80Achieved(achieved)
    }

    @JavascriptInterface
    fun predikV5SetAutoDeleteEnabled(enabled: Boolean): String {
        return VALCoreService.setV5AutoDeleteEnabled(enabled)
    }

    @JavascriptInterface
    fun predikV5RecordRoundResultManual(
        roundId: String,
        lockPrice: Double,
        settlePrice: Double,
        synced: Boolean
    ): String {
        return VALCoreService.recordV5RoundResultManual(roundId, lockPrice, settlePrice, synced)
    }

    fun shutdown() {
        if (VALCoreService.screenCaptureProvider === captureProvider) {
            VALCoreService.screenCaptureProvider = null
        }
        if (VALCoreService.onGeminiCommandResult === geminiResultHandler) {
            VALCoreService.onGeminiCommandResult = null
        }
        if (VALCoreService.onV5Decision === v5DecisionHandler) {
            VALCoreService.onV5Decision = null
        }
        if (VALCoreService.onV5ChallengerCall === v5ChallengerHandler) {
            VALCoreService.onV5ChallengerCall = null
        }
        if (VALCoreService.onV5RoundSettled === v5RoundSettledHandler) {
            VALCoreService.onV5RoundSettled = null
        }
        if (VALCoreService.onV5KeepAwake === v5KeepAwakeHandler) {
            VALCoreService.onV5KeepAwake = null
        }
        if (VALCoreService.onV5Warning === v5WarningHandler) {
            VALCoreService.onV5Warning = null
        }
        runCatching { asyncPool.shutdownNow() }
        runCatching { tts?.stop(); tts?.shutdown() }
    }
}
