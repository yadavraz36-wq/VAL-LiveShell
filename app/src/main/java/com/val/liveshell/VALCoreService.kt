package com.`val`.liveshell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

class VALCoreService : Service() {

    companion object {
        const val ACTION_SAFE_FREEZE = "com.val.liveshell.ACTION_SAFE_FREEZE"
        const val ACTION_ENABLE_PROJECTION = "com.val.liveshell.ACTION_ENABLE_PROJECTION"
        const val ACTION_PREDIK_START = "com.val.liveshell.ACTION_PREDIK_START"
        const val ACTION_PREDIK_STOP = "com.val.liveshell.ACTION_PREDIK_STOP"
        const val CHANNEL_ID = "val_os_core_channel"

        private const val PREFS_NAME = "val_predik_core"
        private const val PREF_ENABLED = "enabled"
        private const val PREF_SETTLE_VENUE = "settle_venue"

        @Volatile var isRunning: Boolean = false
        @Volatile var instance: VALCoreService? = null
        @Volatile var onFreezeCallback: (() -> Unit)? = null
        @Volatile var onProjectionReady: (() -> Unit)? = null

        @Volatile var predikLabEnabled: Boolean = true
        @Volatile var predikFeedRunning: Boolean = false
        @Volatile var lastFeedValid: Boolean = false
        @Volatile var lastSettlePrice: Double = 0.0
        @Volatile var lastSnapshotJson: String = "{}"
        @Volatile var lastRoundEventJson: String = "{}"

        @Volatile var onPredikSnapshot: ((String) -> Unit)? = null
        @Volatile var onPredikRoundEvent: ((String) -> Unit)? = null

        private val venueStateMap = ConcurrentHashMap<String, String>()

        fun getPredikStatusJson(): String {
            val svc = instance
            val states = JSONObject().apply {
                venueStateMap.forEach { (k, v) -> put(k, v) }
            }
            val snapObj = runCatching { JSONObject(lastSnapshotJson) }.getOrDefault(JSONObject())
            val roundObj = runCatching { JSONObject(lastRoundEventJson) }.getOrDefault(JSONObject())
            val out = JSONObject().apply {
                put("serviceRunning", isRunning)
                put("labEnabled", predikLabEnabled)
                put("feedRunning", predikFeedRunning)
                put("feedValid", lastFeedValid)
                put("settlePrice", lastSettlePrice)
                put("venueStates", states)
                put("snapshot", snapObj)
                put("lastRoundEvent", roundObj)
                if (svc != null) {
                    put("recorder", svc.featureRecorder?.getStatsJson() ?: JSONObject())
                    put("lab", svc.formulaLab?.getStatusJson() ?: JSONObject())
                    put("settleVenue", svc.marketFeed?.getConfig()?.settleVenue?.key ?: "bf")
                }
            }
            return out.toString()
        }

        fun getPredikRoundsJson(limit: Int = 50): String {
            val svc = instance ?: return "[]"
            return svc.featureRecorder?.getRecentRoundsJson(limit)?.toString() ?: "[]"
        }

        fun getPredikAnomaliesJson(limit: Int = 50): String {
            val svc = instance ?: return "[]"
            return svc.featureRecorder?.getRecentAnomaliesJson(limit)?.toString() ?: "[]"
        }

        fun getPredikSnapshotsJson(limit: Int = 60): String {
            val svc = instance ?: return "[]"
            return svc.featureRecorder?.getRecentSnapshotsJson(limit)?.toString() ?: "[]"
        }

        fun getActiveFormulaJson(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.formulaLab?.getActiveFormulaJson() ?: """{"ok":false,"error":"LAB_NOT_READY"}"""
        }

        fun applyFormulaJson(rawJson: String): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.formulaLab?.applyFormulaJson(rawJson)?.toString()
                ?: """{"ok":false,"error":"LAB_NOT_READY"}"""
        }

        fun reloadFormulaFromDisk(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.formulaLab?.reloadFormulaFromDisk()?.toString()
                ?: """{"ok":false,"error":"LAB_NOT_READY"}"""
        }

        fun promoteFormulaCandidate(formulaId: String): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.formulaLab?.promoteCandidate(formulaId)?.toString()
                ?: """{"ok":false,"error":"LAB_NOT_READY"}"""
        }

        fun setGeminiConfig(apiKey: String, model: String? = null): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.formulaLab?.setGeminiConfig(apiKey, model)?.toString()
                ?: """{"ok":false,"error":"LAB_NOT_READY"}"""
        }

        fun clearGeminiKey(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            val lab = svc.formulaLab ?: return """{"ok":false,"error":"LAB_NOT_READY"}"""
            lab.clearGeminiKey()
            return """{"ok":true}"""
        }

        fun triggerGeminiReview(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.formulaLab?.triggerGeminiReviewAsync(manual = true)?.toString()
                ?: """{"ok":false,"error":"LAB_NOT_READY"}"""
        }

        fun updatePredikObservation(
            price: Double,
            phase: String,
            remainingMs: Long,
            poolUp: Double,
            poolDown: Double,
            roundId: String
        ) {
            instance?.featureRecorder?.updatePredikObservation(
                price = price,
                phase = phase,
                remainingMs = remainingMs,
                poolUp = poolUp,
                poolDown = poolDown,
                roundId = roundId
            )
        }

        fun updateFeedVenue(settleVenueKey: String): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            val venue = MultiExchangeFeed.Venue.fromKey(settleVenueKey)
            val feed = svc.marketFeed ?: return """{"ok":false,"error":"FEED_NOT_READY"}"""
            feed.updateConfig(feed.getConfig().copy(settleVenue = venue))
            svc.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_SETTLE_VENUE, venue.key)
                .apply()
            return JSONObject().put("ok", true).put("settleVenue", venue.key).toString()
        }

        fun resetPredikSession(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.marketFeed?.resetSessionCounters()
            lastSnapshotJson = "{}"
            lastRoundEventJson = "{}"
            return """{"ok":true}"""
        }

        fun setPredikLabActive(enabled: Boolean): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.applyPredikActive(enabled)
            return JSONObject()
                .put("ok", true)
                .put("labEnabled", predikLabEnabled)
                .put("feedRunning", predikFeedRunning)
                .toString()
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var meshServer: MeshHttpServer? = null

    @Volatile private var projectionEnabled: Boolean = false
    @Volatile private var featureRecorder: FeatureRecorder? = null
    @Volatile private var formulaLab: PaperFormulaLab? = null
    @Volatile private var marketFeed: MultiExchangeFeed? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        isRunning = true
        createChannel()
        startForegroundSafe(enableProjection = false)
        acquireLocks()
        initPredikLab()
        startForegroundSafe(enableProjection = projectionEnabled)
        startMeshServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SAFE_FREEZE -> {
                onFreezeCallback?.invoke()
                stopPredikLabInternal()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ENABLE_PROJECTION -> {
                projectionEnabled = true
                startForegroundSafe(enableProjection = true)
                onProjectionReady?.invoke()
                onProjectionReady = null
            }
            ACTION_PREDIK_START -> applyPredikActive(true)
            ACTION_PREDIK_STOP -> applyPredikActive(false)
        }
        return START_STICKY
    }

    private fun initPredikLab() {
        runCatching {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val enabled = prefs.getBoolean(PREF_ENABLED, true)
            val savedVenue = prefs.getString(PREF_SETTLE_VENUE, "bf") ?: "bf"
            predikLabEnabled = enabled

            val rec = featureRecorder ?: FeatureRecorder(applicationContext).also {
                featureRecorder = it
            }
            rec.start()

            val lab = formulaLab ?: PaperFormulaLab(applicationContext, rec).also {
                formulaLab = it
            }
            lab.start()

            val feed = marketFeed ?: MultiExchangeFeed(object : MultiExchangeFeed.Listener {
                override fun onSnapshot(snapshot: MultiExchangeFeed.MarketSnapshot) {
                    val ev = rec.recordSnapshot(snapshot)
                    val roundEvent = lab.onSnapshot(snapshot, ev)

                    lastFeedValid = snapshot.feedValid
                    lastSettlePrice = snapshot.settlePrice

                    val enrichedStr = runCatching {
                        snapshot.toJson().apply {
                            put("pPx", ev.predikPrice)
                            put("pGap", ev.predikGap)
                            put("pPhase", ev.predikPhase)
                            put("pRem", ev.predikRemMs)
                            put("wknd", if (ev.isWeekend) 1 else 0)
                            put("istH", ev.istHour)
                            put("anomS", ev.anomalyScore)
                            put("anomT", ev.anomalyTag)
                        }.toString()
                    }.getOrDefault("{}")

                    lastSnapshotJson = enrichedStr
                    runCatching { onPredikSnapshot?.invoke(enrichedStr) }

                    if (roundEvent != null) {
                        val rStr = roundEvent.toString()
                        lastRoundEventJson = rStr
                        runCatching { onPredikRoundEvent?.invoke(rStr) }
                    }
                }

                override fun onVenueState(venue: String, connected: Boolean, detail: String) {
                    venueStateMap[venue] = if (connected) "OK:$detail" else "OFF:$detail"
                }
            }).also {
                marketFeed = it
            }

            val venue = MultiExchangeFeed.Venue.fromKey(savedVenue)
            feed.updateConfig(feed.getConfig().copy(settleVenue = venue))

            if (enabled) {
                feed.start()
                predikFeedRunning = feed.isRunning()
            } else {
                predikFeedRunning = false
            }
        }
    }

    private fun applyPredikActive(enabled: Boolean) {
        predikLabEnabled = enabled
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_ENABLED, enabled)
            .apply()

        if (enabled) {
            if (featureRecorder == null || formulaLab == null || marketFeed == null) {
                initPredikLab()
            } else {
                runCatching { featureRecorder?.start() }
                runCatching { formulaLab?.start() }
                runCatching { marketFeed?.start() }
                predikFeedRunning = marketFeed?.isRunning() == true
            }
        } else {
            runCatching { marketFeed?.stop() }
            predikFeedRunning = false
            lastFeedValid = false
        }
        startForegroundSafe(enableProjection = projectionEnabled)
    }

    private fun stopPredikLabInternal() {
        predikFeedRunning = false
        lastFeedValid = false
        runCatching { marketFeed?.stop() }
        runCatching { formulaLab?.stop() }
        runCatching { featureRecorder?.stop() }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "VAL OS Core Engine",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun startForegroundSafe(enableProjection: Boolean) {
        if (enableProjection) projectionEnabled = true
        val freezeIntent = Intent(this, VALCoreService::class.java).apply {
            action = ACTION_SAFE_FREEZE
        }
        val freezePending = PendingIntent.getService(
            this, 1, freezeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusText = when {
            projectionEnabled && predikFeedRunning -> "Mesh :8001 + Vision + Live Feed Active"
            projectionEnabled -> "Mesh :8001 + Screen Vision Active"
            predikFeedRunning -> "Mesh :8001 + 4-Venue Paper Lab Active"
            else -> "Mesh :8001 + Paper Lab Paused"
        }

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("VAL OS v3.4 — predik-lab")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .addAction(
                Notification.Action.Builder(null, "SAFE_FREEZE", freezePending).build()
            )
            .setOngoing(true)
            .build()

        runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                    val fgsType = if (projectionEnabled) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    }
                    startForeground(101, notif, fgsType)
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && projectionEnabled -> {
                    startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                }
                else -> startForeground(101, notif)
            }
        }.onFailure {
            runCatching { startForeground(101, notif) }
        }
    }

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VALOS::CoreWakeLock").apply {
                acquire()
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "VALOS::WifiLock").apply {
                acquire()
            }
        }
    }

    private fun getVaultRoot(): File {
        val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "VAL_OS")
        } else {
            filesDir
        }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun startMeshServer() {
        runCatching {
            meshServer = MeshHttpServer(8001) { getVaultRoot() }.apply { start() }
        }
    }

    override fun onDestroy() {
        isRunning = false
        stopPredikLabInternal()
        runCatching { meshServer?.stop() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private class MeshHttpServer(
        port: Int,
        private val rootProvider: () -> File
    ) : NanoHTTPD(port) {

        private fun withCors(resp: Response): Response {
            resp.addHeader("Access-Control-Allow-Origin", "*")
            resp.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            resp.addHeader("Access-Control-Allow-Headers", "*")
            return resp
        }

        private fun guessMime(name: String): String {
            return when (name.substringAfterLast('.', "").lowercase()) {
                "html", "htm" -> "text/html; charset=utf-8"
                "js", "mjs" -> "application/javascript; charset=utf-8"
                "css" -> "text/css; charset=utf-8"
                "json", "jsonl" -> "application/json; charset=utf-8"
                "svg" -> "image/svg+xml"
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "webp" -> "image/webp"
                "mp4" -> "video/mp4"
                "wav" -> "audio/wav"
                "mp3" -> "audio/mpeg"
                "wasm" -> "application/wasm"
                "glb" -> "model/gltf-binary"
                "gltf" -> "model/gltf+json"
                "txt", "md", "csv" -> "text/plain; charset=utf-8"
                else -> "application/octet-stream"
            }
        }

        private fun queryLimit(session: IHTTPSession, fallback: Int): Int =
            session.parameters?.get("limit")?.firstOrNull()?.toIntOrNull() ?: fallback

        override fun serve(session: IHTTPSession): Response {
            if (session.method == Method.OPTIONS) {
                return withCors(newFixedLengthResponse(Response.Status.OK, "text/plain", ""))
            }
            val uri = session.uri ?: "/"
            return when {
                uri == "/ping" || uri == "/status" -> {
                    val json = JSONObject().apply {
                        put("status", "ok")
                        put("node", "VAL-OS-Pad2")
                        put("accessibility", VALAccessibilityService.instance != null)
                        put("notifications", VALNotificationService.instance != null)
                        put("predikLab", predikFeedRunning)
                        put("predikFeedValid", lastFeedValid)
                        put("settlePx", lastSettlePrice)
                    }
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", json.toString()))
                }
                uri == "/freeze" -> {
                    onFreezeCallback?.invoke()
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", """{"status":"frozen"}"""))
                }
                uri == "/predik/status" -> {
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getPredikStatusJson()))
                }
                uri == "/predik/rounds" -> {
                    val lim = queryLimit(session, 50)
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getPredikRoundsJson(lim)))
                }
                uri == "/predik/anomalies" -> {
                    val lim = queryLimit(session, 50)
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getPredikAnomaliesJson(lim)))
                }
                uri == "/predik/snapshots" -> {
                    val lim = queryLimit(session, 60)
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getPredikSnapshotsJson(lim)))
                }
                uri.startsWith("/files/") -> {
                    val rel = URLDecoder.decode(uri.removePrefix("/files/"), "UTF-8")
                    val root = rootProvider().canonicalFile
                    val rootPrefix = root.path.trimEnd(File.separatorChar) + File.separator
                    val target = File(root, rel).canonicalFile
                    if (!target.path.startsWith(rootPrefix) || !target.exists() || !target.isFile) {
                        withCors(newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found"))
                    } else {
                        withCors(newChunkedResponse(Response.Status.OK, guessMime(target.name), FileInputStream(target)))
                    }
                }
                else -> withCors(newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "VAL Mesh :8001"))
            }
        }
    }
}
