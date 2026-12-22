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
import android.os.SystemClock
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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
        private const val PREF_EXTRA_VENUES = "extra_venues_enabled"
        private const val PREF_TAPE_MIN_USD = "tape_min_usd"
        private const val PREF_LIQ_MIN_USD = "liq_min_usd"
        private const val PREF_AUTO_SNAP_LOCK = "auto_snap_lock"

        @Volatile var isRunning: Boolean = false
        @Volatile var instance: VALCoreService? = null
        @Volatile var onFreezeCallback: (() -> Unit)? = null
        @Volatile var onProjectionReady: (() -> Unit)? = null

        @Volatile var predikLabEnabled: Boolean = true
        @Volatile var predikFeedRunning: Boolean = false
        @Volatile var lastFeedValid: Boolean = false
        @Volatile var lastSettlePrice: Double = 0.0
        @Volatile var lastExtraVenuesConnected: Int = 0
        @Volatile var lastSnapshotJson: String = "{}"
        @Volatile var lastRoundEventJson: String = "{}"

        @Volatile var onPredikSnapshot: ((String) -> Unit)? = null
        @Volatile var onPredikRoundEvent: ((String) -> Unit)? = null
        @Volatile var onGeminiCommandResult: ((String) -> Unit)? = null
        @Volatile var screenCaptureProvider: (() -> String)? = null

        // Preserves full Predik DOM extras when st5 follows up with 6-arg call
        @Volatile private var lastObsMultUp: Double = 0.0
        @Volatile private var lastObsMultDown: Double = 0.0
        @Volatile private var lastObsRecent: String = ""
        @Volatile private var lastObsTargetPx: Double = 0.0
        @Volatile private var lastObsFullElapsedMs: Long = 0L

        private val venueStateMap = ConcurrentHashMap<String, String>()

        fun getPredikStatusJson(): String {
            val svc = instance
            val states = JSONObject().apply {
                venueStateMap.forEach { (k, v) -> put(k, v) }
            }
            val snapObj = runCatching { JSONObject(lastSnapshotJson) }.getOrDefault(JSONObject())
            val roundObj = runCatching { JSONObject(lastRoundEventJson) }.getOrDefault(JSONObject())
            val out = JSONObject().apply {
                put("version", "3.5")
                put("serviceRunning", isRunning)
                put("labEnabled", predikLabEnabled)
                put("feedRunning", predikFeedRunning)
                put("feedValid", lastFeedValid)
                put("settlePrice", lastSettlePrice)
                put("extraVenuesConnected", lastExtraVenuesConnected)
                put("venueStates", states)
                put("snapshot", snapObj)
                put("lastRoundEvent", roundObj)
                put("predikMultUp", lastObsMultUp)
                put("predikMultDown", lastObsMultDown)
                put("predikTargetPrice", lastObsTargetPx)
                put("predikRecent", lastObsRecent)
                if (svc != null) {
                    val cfg = svc.marketFeed?.getConfig()
                    put("recorder", svc.featureRecorder?.getStatsJson() ?: JSONObject())
                    put("lab", svc.formulaLab?.getStatusJson() ?: JSONObject())
                    put("settleVenue", cfg?.settleVenue?.key ?: "bf")
                    put("extraVenuesEnabled", cfg?.enableExtraVenues ?: true)
                    put("tapeMinUsd", cfg?.tapeMinUsd ?: 50_000.0)
                    put("liqMinUsd", cfg?.liqMinUsd ?: 35_000.0)
                    put("autoSnapOnLock", svc.autoSnapOnLock)
                }
            }
            return out.toString()
        }

        fun getPredikChartJson(
            max1s: Int = 120,
            max5s: Int = 80,
            maxTape: Int = 40,
            maxLiqs: Int = 25,
            minTapeUsd: Double = -1.0,
            minLiqUsd: Double = -1.0
        ): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            val feed = svc.marketFeed ?: return """{"ok":false,"error":"FEED_NOT_READY"}"""
            return feed.getChartAndTapeJson(
                max1s = max1s,
                max5s = max5s,
                maxTape = maxTape,
                maxLiqs = maxLiqs,
                minTapeUsd = minTapeUsd,
                minLiqUsd = minLiqUsd
            ).toString()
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

        fun getPredikForensicsJson(limit: Int = 30): String {
            val svc = instance ?: return "[]"
            return svc.featureRecorder?.getRecentForensicsJson(limit)?.toString() ?: "[]"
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

        fun rollbackFormula(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.formulaLab?.rollbackFormula()?.toString()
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

        fun triggerGeminiReview(): String = triggerGeminiReviewWithSnap("")

        fun triggerGeminiReviewWithSnap(attachLossSnapBase64: String = ""): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.formulaLab?.triggerGeminiReviewAsync(
                manual = true,
                attachLossSnapBase64 = attachLossSnapBase64
            )?.toString() ?: """{"ok":false,"error":"LAB_NOT_READY"}"""
        }

        fun askGeminiCommand(
            userPrompt: String,
            imageBase64: String = "",
            attachLatestLossSnap: Boolean = false
        ): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            val lab = svc.formulaLab ?: return """{"ok":false,"error":"LAB_NOT_READY"}"""
            return lab.askGeminiCommandAsync(
                userPrompt = userPrompt,
                imageBase64 = imageBase64,
                attachLatestLossSnap = attachLatestLossSnap
            ) { resObj ->
                runCatching { onGeminiCommandResult?.invoke(resObj.toString()) }
            }.toString()
        }

        fun applyLastGeminiAction(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.formulaLab?.applyLastGeminiAction()?.toString()
                ?: """{"ok":false,"error":"LAB_NOT_READY"}"""
        }

        fun dismissLastGeminiAction(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.formulaLab?.dismissLastGeminiAction()?.toString()
                ?: """{"ok":false,"error":"LAB_NOT_READY"}"""
        }

        fun listHotModulesJson(): String {
            val svc = instance ?: return "[]"
            return svc.formulaLab?.listHotModules()?.toString() ?: "[]"
        }

        fun readHotModule(name: String): String {
            val svc = instance ?: return ""
            return svc.formulaLab?.readHotModule(name) ?: ""
        }

        fun saveHotModule(name: String, content: String): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.formulaLab?.saveHotModule(name, content)?.toString()
                ?: """{"ok":false,"error":"LAB_NOT_READY"}"""
        }

        fun rollbackHotModule(name: String): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.formulaLab?.rollbackHotModule(name)?.toString()
                ?: """{"ok":false,"error":"LAB_NOT_READY"}"""
        }

        fun getUiCardsJson(): String {
            val svc = instance ?: return "[]"
            return svc.formulaLab?.getUiCardsJson()?.toString() ?: "[]"
        }

        fun saveForensicSnapshot(
            roundId: String,
            eventType: String,
            imageBase64: String = "",
            summary: String = "",
            actualDir: String = "",
            signalDir: String = "",
            isWin: Int = -1,
            useScreenCaptureIfEmpty: Boolean = false
        ): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            val rec = svc.featureRecorder ?: return """{"ok":false,"error":"RECORDER_NOT_READY"}"""
            val effImg = if (imageBase64.isNotBlank()) {
                imageBase64
            } else if (useScreenCaptureIfEmpty) {
                runCatching { screenCaptureProvider?.invoke().orEmpty() }.getOrDefault("")
            } else ""
            return rec.saveForensicSnapshot(
                roundId = roundId,
                eventType = eventType,
                imageBase64 = effImg,
                stateJson = lastSnapshotJson,
                summary = summary,
                actualDir = actualDir,
                signalDir = signalDir,
                isWin = isWin
            ).toString()
        }

        fun updatePredikObservation(
            price: Double,
            phase: String,
            remainingMs: Long,
            poolUp: Double,
            poolDown: Double,
            roundId: String
        ) {
            val nowElapsed = SystemClock.elapsedRealtime()
            val keepFullExtras = lastObsFullElapsedMs > 0L && (nowElapsed - lastObsFullElapsedMs) <= 2_000L
            instance?.featureRecorder?.updatePredikObservation(
                price = price,
                phase = phase,
                remainingMs = remainingMs,
                poolUp = poolUp,
                poolDown = poolDown,
                roundId = roundId,
                multUp = if (keepFullExtras) lastObsMultUp else 0.0,
                multDown = if (keepFullExtras) lastObsMultDown else 0.0,
                recentOutcomes = if (keepFullExtras) lastObsRecent else "",
                targetPrice = if (keepFullExtras) lastObsTargetPx else 0.0
            )
        }

        fun updatePredikObservationFull(
            price: Double,
            phase: String,
            remainingMs: Long,
            poolUp: Double,
            poolDown: Double,
            roundId: String,
            multUp: Double = 0.0,
            multDown: Double = 0.0,
            recentOutcomes: String = "",
            targetPrice: Double = 0.0
        ) {
            val nowElapsed = SystemClock.elapsedRealtime()
            val stale = lastObsFullElapsedMs <= 0L || (nowElapsed - lastObsFullElapsedMs) > 3_000L
            val effMUp = when {
                multUp > 1.01 -> multUp
                stale -> 0.0
                else -> lastObsMultUp
            }
            val effMDn = when {
                multDown > 1.01 -> multDown
                stale -> 0.0
                else -> lastObsMultDown
            }
            val effTarget = when {
                targetPrice > 0.0 -> targetPrice
                stale -> 0.0
                else -> lastObsTargetPx
            }
            val effRec = when {
                recentOutcomes.isNotBlank() -> recentOutcomes
                stale -> ""
                else -> lastObsRecent
            }

            lastObsMultUp = effMUp
            lastObsMultDown = effMDn
            lastObsTargetPx = effTarget
            lastObsRecent = effRec
            if (effMUp > 1.01 || effMDn > 1.01 || effTarget > 0.0 || effRec.isNotBlank()) {
                lastObsFullElapsedMs = nowElapsed
            }

            instance?.featureRecorder?.updatePredikObservation(
                price = price,
                phase = phase,
                remainingMs = remainingMs,
                poolUp = poolUp,
                poolDown = poolDown,
                roundId = roundId,
                multUp = effMUp,
                multDown = effMDn,
                recentOutcomes = effRec,
                targetPrice = effTarget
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

        fun updateFeedTapeThresholds(
            tapeMinUsd: Double,
            liqMinUsd: Double,
            bigTradeUsd: Double = -1.0
        ): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            val feed = svc.marketFeed ?: return """{"ok":false,"error":"FEED_NOT_READY"}"""
            val effBig = if (bigTradeUsd > 0.0) bigTradeUsd else feed.getConfig().bigTradeUsd
            feed.updateTapeThresholds(tapeMinUsd, liqMinUsd, effBig)
            val updated = feed.getConfig()
            svc.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_TAPE_MIN_USD, updated.tapeMinUsd.toString())
                .putString(PREF_LIQ_MIN_USD, updated.liqMinUsd.toString())
                .apply()
            return JSONObject()
                .put("ok", true)
                .put("tapeMinUsd", updated.tapeMinUsd)
                .put("liqMinUsd", updated.liqMinUsd)
                .put("bigTradeUsd", updated.bigTradeUsd)
                .toString()
        }

        fun setExtraVenuesEnabled(enabled: Boolean): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            val feed = svc.marketFeed ?: return """{"ok":false,"error":"FEED_NOT_READY"}"""
            feed.setExtraVenuesEnabled(enabled)
            svc.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_EXTRA_VENUES, enabled)
                .apply()
            return JSONObject().put("ok", true).put("extraVenuesEnabled", enabled).toString()
        }

        fun setAutoSnapOnLock(enabled: Boolean): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.autoSnapOnLock = enabled
            svc.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_AUTO_SNAP_LOCK, enabled)
                .apply()
            return JSONObject().put("ok", true).put("autoSnapOnLock", enabled).toString()
        }

        fun setAccessibilityObserveEnabled(enabled: Boolean): String {
            VALAccessibilityService.setAutoObserve(enabled)
            return JSONObject().put("ok", true).put("autoObserve", enabled).toString()
        }

        fun addObservedPackage(pkg: String): String {
            VALAccessibilityService.addObservedPackage(pkg)
            return JSONObject().put("ok", true).put("pkg", pkg).toString()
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
    private var forensicExecutor: ExecutorService? = null

    @Volatile private var projectionEnabled: Boolean = false
    @Volatile private var autoSnapOnLock: Boolean = false
    @Volatile private var featureRecorder: FeatureRecorder? = null
    @Volatile private var formulaLab: PaperFormulaLab? = null
    @Volatile private var marketFeed: MultiExchangeFeed? = null

    private val predikObsHandler: (JSONObject) -> Unit = { parsed ->
        val px = parsed.optDouble("price", 0.0)
        if (px > 0.0) {
            updatePredikObservationFull(
                price = px,
                phase = parsed.optString("phase", "UNKNOWN"),
                remainingMs = parsed.optLong("remainingMs", -1L),
                poolUp = parsed.optDouble("poolUp", 0.0),
                poolDown = parsed.optDouble("poolDown", 0.0),
                roundId = parsed.optString("roundId", ""),
                multUp = parsed.optDouble("multUp", 0.0),
                multDown = parsed.optDouble("multDown", 0.0),
                recentOutcomes = parsed.optString("recentOutcomes", ""),
                targetPrice = parsed.optDouble("targetPrice", 0.0)
            )
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        isRunning = true
        forensicExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "VAL-ForensicIO").apply { isDaemon = true }
        }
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
            val extraEnabled = prefs.getBoolean(PREF_EXTRA_VENUES, true)
            val savedTapeMin = prefs.getString(PREF_TAPE_MIN_USD, "50000")?.toDoubleOrNull() ?: 50_000.0
            val savedLiqMin = prefs.getString(PREF_LIQ_MIN_USD, "35000")?.toDoubleOrNull() ?: 35_000.0
            autoSnapOnLock = prefs.getBoolean(PREF_AUTO_SNAP_LOCK, false)
            predikLabEnabled = enabled

            VALAccessibilityService.onPredikObservation = predikObsHandler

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
                    lastExtraVenuesConnected = snapshot.extraVenuesConnected

                    val obs = rec.getPredikObservation()
                    val obsFresh = obs.isFresh()
                    val enrichedStr = runCatching {
                        snapshot.toJson().apply {
                            put("pPx", ev.predikPrice)
                            put("pGap", ev.predikGap)
                            put("pPhase", ev.predikPhase)
                            put("pRem", ev.predikRemMs)
                            if (obsFresh && obs.multUp > 1.01) put("mUp", obs.multUp)
                            if (obsFresh && obs.multDown > 1.01) put("mDn", obs.multDown)
                            if (obsFresh && obs.targetPrice > 0.0) put("pTgt", obs.targetPrice)
                            if (obsFresh && obs.recentOutcomes.isNotEmpty()) put("pRec", obs.recentOutcomes)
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

                        val evtType = roundEvent.optString("type", "")
                        if (evtType == "SETTLE" && roundEvent.optInt("isWin", -1) == 0) {
                            captureForensicAsync(
                                roundId = roundEvent.optString("roundId", ""),
                                eventType = "LOSS",
                                stateJson = enrichedStr,
                                summary = "${roundEvent.optString("signalDir")} -> ${roundEvent.optString("actualDir")} | ${roundEvent.optString("signalReason")}",
                                actualDir = roundEvent.optString("actualDir", ""),
                                signalDir = roundEvent.optString("signalDir", ""),
                                isWin = 0
                            )
                        } else if (evtType == "LOCK" && autoSnapOnLock) {
                            captureForensicAsync(
                                roundId = roundEvent.optString("roundId", ""),
                                eventType = "LOCK",
                                stateJson = enrichedStr,
                                summary = "LOCK ${roundEvent.optString("dir")} (${roundEvent.optDouble("score", 0.0)}) | ${roundEvent.optString("reason")}",
                                actualDir = "",
                                signalDir = roundEvent.optString("dir", ""),
                                isWin = -1
                            )
                        }
                    }
                }

                override fun onVenueState(venue: String, connected: Boolean, detail: String) {
                    venueStateMap[venue] = if (connected) "OK:$detail" else "OFF:$detail"
                }
            }).also {
                marketFeed = it
            }

            val venue = MultiExchangeFeed.Venue.fromKey(savedVenue)
            feed.updateConfig(
                feed.getConfig().copy(
                    settleVenue = venue,
                    enableExtraVenues = extraEnabled,
                    tapeMinUsd = savedTapeMin.coerceIn(10_000.0, 10_000_000.0),
                    liqMinUsd = savedLiqMin.coerceIn(5_000.0, 5_000_000.0)
                )
            )

            if (enabled) {
                feed.start()
                predikFeedRunning = feed.isRunning()
            } else {
                predikFeedRunning = false
            }
        }
    }

    private fun captureForensicAsync(
        roundId: String,
        eventType: String,
        stateJson: String,
        summary: String,
        actualDir: String,
        signalDir: String,
        isWin: Int
    ) {
        val exec = forensicExecutor ?: return
        val rec = featureRecorder ?: return
        exec.execute {
            runCatching {
                val imgB64 = runCatching { screenCaptureProvider?.invoke().orEmpty() }.getOrDefault("")
                rec.saveForensicSnapshot(
                    roundId = roundId,
                    eventType = eventType,
                    imageBase64 = imgB64,
                    stateJson = stateJson,
                    summary = summary,
                    actualDir = actualDir,
                    signalDir = signalDir,
                    isWin = isWin
                )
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
                VALAccessibilityService.onPredikObservation = predikObsHandler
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
        if (VALAccessibilityService.onPredikObservation === predikObsHandler) {
            VALAccessibilityService.onPredikObservation = null
        }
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
            projectionEnabled && predikFeedRunning -> "Mesh :8001 + Vision + Multi-Venue Feed"
            projectionEnabled -> "Mesh :8001 + Screen Vision Active"
            predikFeedRunning -> "Mesh :8001 + Multi-Venue Paper Lab Active"
            else -> "Mesh :8001 + Paper Lab Paused"
        }

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("VAL OS v3.5 — predik-lab")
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
        runCatching { forensicExecutor?.shutdownNow() }
        forensicExecutor = null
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

        private fun queryInt(session: IHTTPSession, key: String, fallback: Int): Int =
            session.parameters?.get(key)?.firstOrNull()?.toIntOrNull() ?: fallback

        private fun queryDouble(session: IHTTPSession, key: String, fallback: Double): Double =
            session.parameters?.get(key)?.firstOrNull()?.toDoubleOrNull() ?: fallback

        override fun serve(session: IHTTPSession): Response {
            if (session.method == Method.OPTIONS) {
                return withCors(newFixedLengthResponse(Response.Status.OK, "text/plain", ""))
            }
            val uri = session.uri ?: "/"
            return when {
                uri == "/ping" || uri == "/status" -> {
                    val json = JSONObject().apply {
                        put("status", "ok")
                        put("version", "3.5")
                        put("node", "VAL-OS-Pad2")
                        put("accessibility", VALAccessibilityService.instance != null)
                        put("notifications", VALNotificationService.instance != null)
                        put("predikLab", predikFeedRunning)
                        put("predikFeedValid", lastFeedValid)
                        put("extraVenues", lastExtraVenuesConnected)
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
                uri == "/predik/chart" -> {
                    val payload = getPredikChartJson(
                        max1s = queryInt(session, "max1s", 120),
                        max5s = queryInt(session, "max5s", 80),
                        maxTape = queryInt(session, "maxTape", 40),
                        maxLiqs = queryInt(session, "maxLiqs", 25),
                        minTapeUsd = queryDouble(session, "minTapeUsd", -1.0),
                        minLiqUsd = queryDouble(session, "minLiqUsd", -1.0)
                    )
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", payload))
                }
                uri == "/predik/rounds" -> {
                    val lim = queryInt(session, "limit", 50)
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getPredikRoundsJson(lim)))
                }
                uri == "/predik/anomalies" -> {
                    val lim = queryInt(session, "limit", 50)
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getPredikAnomaliesJson(lim)))
                }
                uri == "/predik/snapshots" -> {
                    val lim = queryInt(session, "limit", 60)
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getPredikSnapshotsJson(lim)))
                }
                uri == "/predik/forensics" -> {
                    val lim = queryInt(session, "limit", 30)
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getPredikForensicsJson(lim)))
                }
                uri == "/predik/formula" -> {
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getActiveFormulaJson()))
                }
                uri == "/predik/modules" -> {
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", listHotModulesJson()))
                }
                uri == "/predik/ui_cards" -> {
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getUiCardsJson()))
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
