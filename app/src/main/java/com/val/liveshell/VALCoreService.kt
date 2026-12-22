package com.`val`.liveshell

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.RectF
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
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs

class VALCoreService : Service() {

    private data class ActiveV5Round(
        val roundId: String,
        var tabSeconds: Int = 10,
        var synced: Boolean = false,
        var hadDueling: Boolean = false,
        var lockEpochMs: Long = 0L,
        var lockPrice: Double = 0.0,
        var lastLivePrice: Double = 0.0,
        var lastTargetPrice: Double = 0.0,
        var mausam: String = "CLEAR",
        var decisionSide: String = "NONE",
        var decisionAction: String = "WAIT",
        var decisionLocked: Boolean = false,
        var decisionRelToLockMs: Long = -2_000L,
        var challengerCall: ChallengerLabEngine.ShadowCall? = null,
        var settled: Boolean = false,
        val createdAtWallMs: Long = System.currentTimeMillis()
    )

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
        private const val PREF_V5_ARCHIVE_ENABLED = "v5_archive_enabled"
        private const val PREF_V5_SAVE_SPLIT = "v5_save_split"
        private const val PREF_V5_ARCHIVE_INTERVAL_MS = "v5_archive_interval_ms"
        private const val PREF_V5_EDGE80_ACHIEVED = "v5_edge80_achieved"
        private const val PREF_V5_GENTLE_DIM = "v5_gentle_dim"
        private const val PREF_V5_DIM_LEVEL = "v5_dim_level"
        private const val PREF_V5_CAPTURE_ENABLED = "v5_capture_enabled"
        private const val NEWS_CALENDAR_FILE = "news_calendar.json"
        private const val MAX_TRACKED_V5_ROUNDS = 40
        private const val MAX_SETTLED_IDS = 120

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

        // v5.0 live state caches
        @Volatile var lastV5DecisionJson: String = "{}"
        @Volatile var lastV5ChallengerJson: String = "{}"
        @Volatile var lastV5AnchorJson: String = "{}"
        @Volatile var lastV5KeepAwakeJson: String = "{}"
        @Volatile var lastV5RoundEventJson: String = "{}"

        @Volatile var onPredikSnapshot: ((String) -> Unit)? = null
        @Volatile var onPredikRoundEvent: ((String) -> Unit)? = null
        @Volatile var onV5Decision: ((String) -> Unit)? = null
        @Volatile var onV5ChallengerCall: ((String) -> Unit)? = null
        @Volatile var onV5RoundSettled: ((String) -> Unit)? = null
        @Volatile var onV5KeepAwake: ((String) -> Unit)? = null
        @Volatile var onV5Warning: ((String) -> Unit)? = null
        @Volatile var onGeminiCommandResult: ((String) -> Unit)? = null
        @Volatile var screenCaptureProvider: (() -> String)? = null

        // Preserves full Predik DOM extras when 6-arg legacy call follows full call
        @Volatile private var lastObsMultUp: Double = 0.0
        @Volatile private var lastObsMultDown: Double = 0.0
        @Volatile private var lastObsRecent: String = ""
        @Volatile private var lastObsTargetPx: Double = 0.0
        @Volatile private var lastObsTabSeconds: Int = 10
        @Volatile private var lastObsWrongTab: Boolean = false
        @Volatile private var lastObsSynced: Boolean = false
        @Volatile private var lastObsLockEpochMs: Long = 0L
        @Volatile private var lastObsV5Phase: String = "UNKNOWN"
        @Volatile private var lastObsPoolInr: Double = 0.0
        @Volatile private var lastObsFullElapsedMs: Long = 0L

        private val venueStateMap = ConcurrentHashMap<String, String>()

        private fun mapLegacyToV5Phase(legacyPhase: String): String = when (legacyPhase.uppercase()) {
            "BID", "PREDICT" -> "PREDICT"
            "LOCK", "DUELING" -> "DUELING"
            "RESULTS", "RESULT" -> "RESULTS"
            else -> "UNKNOWN"
        }

        private fun mapV5ToLegacyPhase(v5Phase: String): String = when (v5Phase.uppercase()) {
            "PREDICT", "BID" -> "BID"
            "DUELING", "LOCK" -> "LOCK"
            "RESULTS", "RESULT" -> "RESULTS"
            else -> "UNKNOWN"
        }

        // ---------------------------------------------------------------------
        // Build #34 Status & Existing Endpoints (Preserved)
        // ---------------------------------------------------------------------

        fun getPredikStatusJson(): String {
            val svc = instance
            val states = JSONObject().apply {
                venueStateMap.forEach { (k, v) -> put(k, v) }
            }
            val snapObj = runCatching { JSONObject(lastSnapshotJson) }.getOrDefault(JSONObject())
            val roundObj = runCatching { JSONObject(lastRoundEventJson) }.getOrDefault(JSONObject())
            val out = JSONObject().apply {
                put("version", "5.0")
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
                put("predikTabSeconds", lastObsTabSeconds)
                put("predikWrongTab", lastObsWrongTab)
                put("predikSynced", lastObsSynced)
                put("predikV5Phase", lastObsV5Phase)
                put("predikPoolInr", lastObsPoolInr)
                if (svc != null) {
                    val cfg = svc.marketFeed?.getConfig()
                    put("recorder", svc.featureRecorder?.getStatsJson() ?: JSONObject())
                    put("lab", svc.formulaLab?.getStatusJson() ?: JSONObject())
                    put("settleVenue", cfg?.settleVenue?.key ?: "bf")
                    put("extraVenuesEnabled", cfg?.enableExtraVenues ?: true)
                    put("tapeMinUsd", cfg?.tapeMinUsd ?: 50_000.0)
                    put("liqMinUsd", cfg?.liqMinUsd ?: 35_000.0)
                    put("autoSnapOnLock", svc.autoSnapOnLock)
                    put("v5", runCatching { JSONObject(getV5StatusJson()) }.getOrDefault(JSONObject()))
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
            val vis = svc.visualArchive?.getLatestVisualSnapshot()
            val chalCall = svc.challengerLab?.getLastShadowCall()
            val mausam = svc.controlV5?.getCurrentMausam()?.name ?: "CLEAR"
            val nowMs = System.currentTimeMillis()
            val relMs = if (lastObsLockEpochMs > 0L) nowMs - lastObsLockEpochMs else 0L
            return rec.saveForensicSnapshot(
                roundId = roundId,
                eventType = eventType,
                imageBase64 = effImg,
                stateJson = lastSnapshotJson,
                summary = summary,
                actualDir = actualDir,
                signalDir = signalDir,
                isWin = isWin,
                mausam = mausam,
                relToLockMs = relMs,
                lockEpochMs = lastObsLockEpochMs,
                synced = lastObsSynced,
                tabSeconds = lastObsTabSeconds,
                visSpeedPx = vis?.visualSpikeSpeedPxPerSec ?: 0.0,
                tapeScrollNorm = vis?.tapeScrollSpeedNorm ?: 0.0,
                challengerSide = chalCall?.side?.name ?: "NONE",
                challengerZoneId = chalCall?.matchedZoneId ?: ""
            ).toString()
        }

        // ---------------------------------------------------------------------
        // VAL OS v5.0 Static Controls & Telemetry (Used by VALBridge / MainActivity)
        // ---------------------------------------------------------------------

        fun attachKeepAwakeActivity(activity: Activity) {
            instance?.keepAwakeManager?.attachActivity(activity)
        }

        fun detachKeepAwakeActivity(activity: Activity) {
            instance?.keepAwakeManager?.detachActivity(activity)
        }

        fun getV5StatusJson(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return JSONObject().apply {
                put("version", "5.0")
                put("serviceRunning", isRunning)
                put("labEnabled", predikLabEnabled)
                put("feedRunning", predikFeedRunning)
                put("control", runCatching { JSONObject(svc.controlV5?.getStatusJson() ?: "{}") }.getOrDefault(JSONObject()))
                put("challenger", runCatching { JSONObject(svc.challengerLab?.getStatusJson() ?: "{}") }.getOrDefault(JSONObject()))
                put("archive", runCatching { JSONObject(svc.visualArchive?.getStorageReportJson() ?: "{}") }.getOrDefault(JSONObject()))
                put("keepAwake", runCatching { JSONObject(svc.keepAwakeManager?.getStatusJson() ?: "{}") }.getOrDefault(JSONObject()))
                put("capture", runCatching { JSONObject(VALAccessibilityService.instance?.getCaptureStatsJson() ?: "{}") }.getOrDefault(JSONObject()))
                put("storage", svc.featureRecorder?.getStorageHealthJson() ?: JSONObject())
                put("lastDecision", runCatching { JSONObject(lastV5DecisionJson) }.getOrDefault(JSONObject()))
                put("lastChallenger", runCatching { JSONObject(lastV5ChallengerJson) }.getOrDefault(JSONObject()))
                put("lastRoundSettled", runCatching { JSONObject(lastV5RoundEventJson) }.getOrDefault(JSONObject()))
                put("predikV5Phase", lastObsV5Phase)
                put("predikTabSeconds", lastObsTabSeconds)
                put("predikWrongTab", lastObsWrongTab)
                put("predikSynced", lastObsSynced)
                put("predikPoolInr", lastObsPoolInr)
                put("predikLockEpochMs", lastObsLockEpochMs)
            }.toString()
        }

        fun getV5ScoreboardJson(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.controlV5?.getScoreboardJson() ?: """{"ok":false,"error":"CONTROL_NOT_READY"}"""
        }

        fun getV5ChallengerJson(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.challengerLab?.getStatusJson() ?: """{"ok":false,"error":"CHALLENGER_NOT_READY"}"""
        }

        fun getV5ChallengerHistoryJson(limit: Int = 200): String {
            val svc = instance ?: return "[]"
            return svc.featureRecorder?.getChallengerHistoryJson(limit)?.toString() ?: "[]"
        }

        fun getV5ArchiveStatusJson(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.visualArchive?.getStorageReportJson() ?: """{"ok":false,"error":"ARCHIVE_NOT_READY"}"""
        }

        fun getV5ArchivedRoundsJson(limit: Int = 100): String {
            val svc = instance ?: return "[]"
            return svc.visualArchive?.getRecentArchivedRounds(limit)?.toString() ?: "[]"
        }

        fun getV5KeepAwakeJson(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.keepAwakeManager?.getStatusJson() ?: """{"ok":false,"error":"KEEPAWAKE_NOT_READY"}"""
        }

        fun getV5CaptureStatsJson(): String {
            return VALAccessibilityService.instance?.getCaptureStatsJson()
                ?: """{"apiSupported":false,"error":"A11Y_NOT_CONNECTED"}"""
        }

        fun getV5RoundsByMausamJson(mausam: String, limit: Int = 200): String {
            val svc = instance ?: return "[]"
            return svc.featureRecorder?.getRoundsByMausamJson(mausam, limit)?.toString() ?: "[]"
        }

        fun getV5StorageHealthJson(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return svc.featureRecorder?.getStorageHealthJson()?.toString()
                ?: """{"ok":false,"error":"RECORDER_NOT_READY"}"""
        }

        fun setV5Paused(paused: Boolean): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.controlV5?.setManualPaused(paused)
            svc.keepAwakeManager?.setManualPaused(paused)
            return JSONObject().put("ok", true).put("paused", paused).toString()
        }

        fun triggerV5KillSwitch(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.controlV5?.triggerKillSwitch()
            svc.keepAwakeManager?.triggerKillSwitch()
            VALAccessibilityService.setScreenCaptureEnabled(false)
            return JSONObject().put("ok", true).put("killSwitch", true).toString()
        }

        fun clearV5KillSwitch(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.controlV5?.clearKillSwitch()
            svc.keepAwakeManager?.clearKillSwitch()
            VALAccessibilityService.setScreenCaptureEnabled(
                svc.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(PREF_V5_CAPTURE_ENABLED, true)
            )
            return JSONObject().put("ok", true).put("killSwitch", false).toString()
        }

        fun setV5KeepAwakeManual(enabled: Boolean): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.keepAwakeManager?.setManualOverride(enabled)
            return svc.keepAwakeManager?.getStatusJson() ?: """{"ok":false,"error":"KEEPAWAKE_NOT_READY"}"""
        }

        fun setV5GentleDim(
            enabled: Boolean,
            level: Float = ScreenKeepAwakeManager.DEFAULT_DIM_BRIGHTNESS
        ): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.keepAwakeManager?.setGentleDim(enabled, level)
            svc.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_V5_GENTLE_DIM, enabled)
                .putFloat(PREF_V5_DIM_LEVEL, level)
                .apply()
            return svc.keepAwakeManager?.getStatusJson() ?: """{"ok":false,"error":"KEEPAWAKE_NOT_READY"}"""
        }

        fun setV5ScreenCaptureEnabled(enabled: Boolean): String {
            val svc = instance
            VALAccessibilityService.setScreenCaptureEnabled(enabled)
            svc?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()
                ?.putBoolean(PREF_V5_CAPTURE_ENABLED, enabled)
                ?.apply()
            return JSONObject().put("ok", true).put("screenCaptureEnabled", enabled).toString()
        }

        fun setV5ArchiveEnabled(enabled: Boolean): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.visualArchive?.setArchiveEnabled(enabled)
            svc.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_V5_ARCHIVE_ENABLED, enabled)
                .apply()
            return JSONObject().put("ok", true).put("archiveEnabled", enabled).toString()
        }

        fun setV5SaveSplitFrame(enabled: Boolean): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.visualArchive?.setSaveSplitFrameToo(enabled)
            svc.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_V5_SAVE_SPLIT, enabled)
                .apply()
            return JSONObject().put("ok", true).put("saveSplitFrame", enabled).toString()
        }

        fun setV5ArchiveIntervalMs(intervalMs: Long): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            val clamped = intervalMs.coerceIn(150L, 2_000L)
            svc.visualArchive?.setCaptureIntervalMs(clamped)
            svc.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(PREF_V5_ARCHIVE_INTERVAL_MS, clamped)
                .apply()
            return JSONObject().put("ok", true).put("captureIntervalMs", clamped).toString()
        }

        fun setV5ManualBounds(
            predikLeft: Float,
            predikTop: Float,
            predikRight: Float,
            predikBottom: Float,
            aggrLeft: Float,
            aggrTop: Float,
            aggrRight: Float,
            aggrBottom: Float
        ): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            val pRect = if (predikRight > predikLeft && predikBottom > predikTop) {
                RectF(predikLeft, predikTop, predikRight, predikBottom)
            } else null
            val aRect = if (aggrRight > aggrLeft && aggrBottom > aggrTop) {
                RectF(aggrLeft, aggrTop, aggrRight, aggrBottom)
            } else null
            svc.visualArchive?.setManualBounds(pRect, aRect)
            return svc.visualArchive?.getAnchorState()?.toJson()?.toString()
                ?: """{"ok":false,"error":"ARCHIVE_NOT_READY"}"""
        }

        fun clearV5ManualBounds(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.visualArchive?.clearManualBounds()
            return JSONObject().put("ok", true).toString()
        }

        fun forceV5Recalibrate(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.visualArchive?.forceRecalibrate()
            return JSONObject().put("ok", true).toString()
        }

        fun triggerV5FrameCaptureNow(): String {
            val ok = VALAccessibilityService.instance?.captureFrameNow("MANUAL") == true
            return JSONObject().put("ok", ok).toString()
        }

        fun triggerV5ChallengerAudit(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.challengerLab?.triggerAuditNow()
            return JSONObject().put("ok", true).toString()
        }

        fun reloadV5NewsCalendar(): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            val count = svc.controlV5?.reloadNewsCalendar() ?: 0
            return JSONObject().put("ok", true).put("eventsLoaded", count).toString()
        }

        fun setV5NewsCalendarJson(rawJson: String): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            return try {
                val trimmed = rawJson.trim()
                if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed)
                File(svc.filesDir, NEWS_CALENDAR_FILE).writeText(trimmed, Charsets.UTF_8)
                val count = svc.controlV5?.reloadNewsCalendar() ?: 0
                JSONObject().put("ok", true).put("eventsLoaded", count).toString()
            } catch (t: Throwable) {
                JSONObject().put("ok", false).put("error", t.message ?: "INVALID_JSON").toString()
            }
        }

        fun setV5Edge80Achieved(achieved: Boolean): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            svc.featureRecorder?.setEdge80Achieved(achieved)
            svc.visualArchive?.setEdge80Achieved(achieved)
            svc.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_V5_EDGE80_ACHIEVED, achieved)
                .apply()
            return JSONObject()
                .put("ok", true)
                .put("edge80Achieved", achieved)
                .put("autoDeleteEnabled", svc.featureRecorder?.isAutoDeleteEnabled() ?: false)
                .toString()
        }

        fun setV5AutoDeleteEnabled(enabled: Boolean): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            val applied = svc.featureRecorder?.setAutoDeleteEnabled(enabled) ?: false
            return JSONObject()
                .put("ok", applied)
                .put("requested", enabled)
                .put("autoDeleteEnabled", svc.featureRecorder?.isAutoDeleteEnabled() ?: false)
                .toString()
        }

        fun recordV5RoundResultManual(
            roundId: String,
            lockPrice: Double,
            settlePrice: Double,
            synced: Boolean = true
        ): String {
            val svc = instance ?: return """{"ok":false,"error":"SERVICE_STOPPED"}"""
            val ok = svc.settleV5RoundInternal(roundId, lockPrice, settlePrice, synced, "MANUAL")
            return JSONObject().put("ok", ok).put("roundId", roundId).toString()
        }

        // ---------------------------------------------------------------------
        // Predik DOM Observation Bridges (Legacy 6-arg + v5.0 Full)
        // ---------------------------------------------------------------------

        fun updatePredikObservation(
            price: Double,
            phase: String,
            remainingMs: Long,
            poolUp: Double,
            poolDown: Double,
            roundId: String
        ) {
            val nowElapsed = SystemClock.elapsedRealtime()
            val keepFullExtras = lastObsFullElapsedMs > 0L && (nowElapsed - lastObsFullElapsedMs) <= 2_500L
            val effV5Phase = if (keepFullExtras && lastObsV5Phase != "UNKNOWN") {
                lastObsV5Phase
            } else {
                mapLegacyToV5Phase(phase)
            }
            val effTab = if (keepFullExtras) lastObsTabSeconds else 10
            val effSynced = if (keepFullExtras) lastObsSynced else (price > 0.0 && effV5Phase != "UNKNOWN")
            val effLockEpoch = if (keepFullExtras) lastObsLockEpochMs else 0L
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
                targetPrice = if (keepFullExtras) lastObsTargetPx else 0.0,
                tabSeconds = effTab,
                synced = effSynced,
                lockEpochMs = effLockEpoch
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
            targetPrice: Double = 0.0,
            tabSeconds: Int = 10,
            synced: Boolean = true,
            lockEpochMs: Long = 0L,
            v5Phase: String = "",
            poolInr: Double = 0.0,
            wrongTab: Boolean = false
        ) {
            val nowWall = System.currentTimeMillis()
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
            val effV5Phase = if (v5Phase.isNotBlank()) v5Phase.uppercase() else mapLegacyToV5Phase(phase)
            val effLegacyPhase = mapV5ToLegacyPhase(if (phase.isNotBlank()) phase else effV5Phase)
            val effPoolInr = when {
                poolInr > 0.0 -> poolInr
                poolUp > 0.0 || poolDown > 0.0 -> poolUp + poolDown
                stale -> 0.0
                else -> lastObsPoolInr
            }
            val effLockEpoch = when {
                lockEpochMs > 0L -> lockEpochMs
                effV5Phase == "PREDICT" && remainingMs >= 0L -> nowWall + remainingMs
                else -> 0L
            }
            val effTab = if (tabSeconds > 0) tabSeconds else 10
            val effWrongTab = wrongTab || (effTab != 10)
            val effSynced = synced && price > 0.0 && effV5Phase != "UNKNOWN"

            lastObsMultUp = effMUp
            lastObsMultDown = effMDn
            lastObsTargetPx = effTarget
            lastObsRecent = effRec
            lastObsTabSeconds = effTab
            lastObsWrongTab = effWrongTab
            lastObsSynced = effSynced
            lastObsLockEpochMs = effLockEpoch
            lastObsV5Phase = effV5Phase
            lastObsPoolInr = effPoolInr
            lastObsFullElapsedMs = nowElapsed

            // Keep legacy phase (BID/LOCK/RESULTS) in FeatureRecorder for Build #34 PaperFormulaLab
            instance?.featureRecorder?.updatePredikObservation(
                price = price,
                phase = effLegacyPhase,
                remainingMs = remainingMs,
                poolUp = poolUp,
                poolDown = poolDown,
                roundId = roundId,
                multUp = effMUp,
                multDown = effMDn,
                recentOutcomes = effRec,
                targetPrice = effTarget,
                tabSeconds = effTab,
                synced = effSynced,
                lockEpochMs = effLockEpoch
            )

            instance?.onV5PredikDomUpdate(
                roundId = roundId,
                v5Phase = effV5Phase,
                remainingMs = remainingMs,
                lockEpochMs = effLockEpoch,
                targetPrice = effTarget,
                livePrice = price,
                poolInr = effPoolInr,
                multUp = effMUp,
                multDown = effMDn,
                recentDots = effRec,
                tabSeconds = effTab,
                wrongTab = effWrongTab,
                synced = effSynced,
                nowWallMs = nowWall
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
            svc.v5CandlesSeeded = false
            lastSnapshotJson = "{}"
            lastRoundEventJson = "{}"
            lastV5DecisionJson = "{}"
            lastV5ChallengerJson = "{}"
            lastV5RoundEventJson = "{}"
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

    // VAL OS v5.0 modules
    @Volatile private var keepAwakeManager: ScreenKeepAwakeManager? = null
    @Volatile private var controlV5: ControlEngineV5? = null
    @Volatile private var visualArchive: VisualSpikeArchive? = null
    @Volatile private var challengerLab: ChallengerLabEngine? = null
    @Volatile private var v5CandlesSeeded: Boolean = false

    // Bounded v5 round tracking for clean real-price settlement (no duplicate/fake scoring)
    private val roundTrackLock = Any()
    private val trackedV5Rounds = LinkedHashMap<String, ActiveV5Round>()
    private val settledV5Ids = ArrayDeque<String>()
    private var lastObservedV5RoundId: String = ""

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
                targetPrice = parsed.optDouble("targetPrice", 0.0),
                tabSeconds = parsed.optInt("tabSeconds", 10),
                synced = parsed.optBoolean("synced", false),
                lockEpochMs = parsed.optLong("lockEpochMs", 0L),
                v5Phase = parsed.optString("v5Phase", ""),
                poolInr = parsed.optDouble("poolInr", 0.0),
                wrongTab = parsed.optBoolean("wrongTab", false)
            )
        }
    }

    private val v5ScreenFrameHandler: (Bitmap, Long) -> Unit = { bmp, tsMs ->
        val archive = visualArchive
        val ctrl = controlV5
        val rec = featureRecorder
        val chal = challengerLab
        val feed = marketFeed
        if (archive != null && predikLabEnabled) {
            runCatching {
                feed?.getRawTelemetryV5()?.let { archive.updateRawTelemetry(it) }
                archive.updatePredikMeta(buildCurrentV5PredikMeta(tsMs))
                val analysis = archive.ingestFrame(bmp, tsMs)
                val vis = analysis.visualSnapshot
                ctrl?.updateVisualSnapshot(vis)
                rec?.updateVisualStateV5(vis)
                lastV5AnchorJson = analysis.anchor.toJson().toString()

                if (chal != null && lastObsV5Phase == "PREDICT" && lastObsLockEpochMs > 0L) {
                    val rId = rec?.getPredikObservation()?.roundId.orEmpty()
                    if (rId.isNotBlank() && rId != "NO_ROUND") {
                        val sideHint = when (vis.visualSpikeSide) {
                            ControlEngineV5.Side.UP -> 1
                            ControlEngineV5.Side.DOWN -> -1
                            ControlEngineV5.Side.NONE -> 0
                        }
                        chal.recordClockEvent(
                            roundId = rId,
                            streamType = ChallengerLabEngine.StreamType.VISION,
                            eventTsMs = tsMs,
                            lockEpochMs = lastObsLockEpochMs,
                            valueA = vis.visualSpikeSpeedPxPerSec,
                            valueB = vis.tapeScrollSpeedNorm,
                            valueC = vis.visualRetractionRatio,
                            sideHint = sideHint
                        )
                    }
                }
            }
        }
    }

    private val v5TabWarningHandler: (Int) -> Unit = { tabSec ->
        val msg = JSONObject().apply {
            put("type", "WRONG_TAB")
            put("tabSeconds", tabSec)
            put("message", "Switch Predik back to 10s tab (detected ${tabSec}s)")
            put("tsMs", System.currentTimeMillis())
        }.toString()
        runCatching { onV5Warning?.invoke(msg) }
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
            val v5ArchiveEnabled = prefs.getBoolean(PREF_V5_ARCHIVE_ENABLED, true)
            val v5SaveSplit = prefs.getBoolean(PREF_V5_SAVE_SPLIT, false)
            val v5ArchiveInterval = prefs.getLong(PREF_V5_ARCHIVE_INTERVAL_MS, 500L)
            val v5Edge80 = prefs.getBoolean(PREF_V5_EDGE80_ACHIEVED, false)
            val v5GentleDim = prefs.getBoolean(PREF_V5_GENTLE_DIM, false)
            val v5DimLevel = prefs.getFloat(PREF_V5_DIM_LEVEL, ScreenKeepAwakeManager.DEFAULT_DIM_BRIGHTNESS)
            val v5CaptureEnabled = prefs.getBoolean(PREF_V5_CAPTURE_ENABLED, true)
            predikLabEnabled = enabled

            val rec = featureRecorder ?: FeatureRecorder(applicationContext).also {
                featureRecorder = it
            }
            rec.setEdge80Achieved(v5Edge80)
            rec.start()

            val lab = formulaLab ?: PaperFormulaLab(applicationContext, rec).also {
                formulaLab = it
            }
            lab.start()

            // v5.0 Keep-Awake Manager (overlay + gentle dim + battery/heat warnings)
            val ka = keepAwakeManager ?: ScreenKeepAwakeManager(applicationContext).also {
                keepAwakeManager = it
            }
            ka.setGentleDim(v5GentleDim, v5DimLevel)
            ka.start()
            ka.addListener { state ->
                val json = state.toJson().toString()
                lastV5KeepAwakeJson = json
                runCatching { onV5KeepAwake?.invoke(json) }
                if (state.warnings.isNotEmpty()) {
                    val warn = JSONObject().apply {
                        put("type", "DEVICE_WARNING")
                        put("warnings", state.toJson().optJSONArray("warnings"))
                        put("batteryPct", state.batteryPct)
                        put("isCharging", state.isCharging)
                        put("tsMs", state.updatedAtMs)
                    }.toString()
                    runCatching { onV5Warning?.invoke(warn) }
                }
            }

            // v5.0 Control Engine (10s rounds only, t - 2s strict, mausam ledger)
            val ctrl = controlV5 ?: ControlEngineV5(applicationContext).also {
                controlV5 = it
            }
            ctrl.addDecisionListener { dec ->
                val json = dec.toJson().toString()
                lastV5DecisionJson = json
                runCatching { onV5Decision?.invoke(json) }
            }

            // v5.0 Standalone Challenger Lab (~90% precision hunt sandbox)
            val chal = challengerLab ?: ChallengerLabEngine(applicationContext).also {
                challengerLab = it
            }
            chal.addCallListener { call ->
                val json = call.toJson().toString()
                lastV5ChallengerJson = json
                runCatching { onV5ChallengerCall?.invoke(json) }
            }

            // v5.0 Visual Auto-Detect + Spike Speed + Zero-Auto-Delete Archive
            val archive = visualArchive ?: VisualSpikeArchive(applicationContext).also {
                visualArchive = it
            }
            archive.setArchiveEnabled(v5ArchiveEnabled)
            archive.setSaveSplitFrameToo(v5SaveSplit)
            archive.setCaptureIntervalMs(v5ArchiveInterval)
            archive.setEdge80Achieved(v5Edge80)
            archive.addAutoDetectListener { detected ->
                ka.setAutoDetected(detected && predikLabEnabled)
            }
            archive.addAnchorListener { anchor ->
                lastV5AnchorJson = anchor.toJson().toString()
            }

            // Attach AccessibilityService hooks (DOM + API 30+ live frame capture)
            VALAccessibilityService.onPredikObservation = predikObsHandler
            VALAccessibilityService.onScreenFrame = v5ScreenFrameHandler
            VALAccessibilityService.onPredikTabWarning = v5TabWarningHandler
            VALAccessibilityService.setScreenCaptureEnabled(v5CaptureEnabled)

            val feed = marketFeed ?: MultiExchangeFeed(object : MultiExchangeFeed.Listener {
                override fun onSnapshot(snapshot: MultiExchangeFeed.MarketSnapshot) {
                    val ev = rec.recordSnapshot(snapshot)
                    val roundEvent = lab.onSnapshot(snapshot, ev)

                    lastFeedValid = snapshot.feedValid
                    lastSettlePrice = snapshot.settlePrice
                    lastExtraVenuesConnected = snapshot.extraVenuesConnected

                    val v5Dec = runV5CycleFromFeed(snapshot)
                    val obs = rec.getPredikObservation()
                    val obsFresh = obs.isFresh()
                    val enrichedStr = runCatching {
                        snapshot.toJson().apply {
                            put("pPx", ev.predikPrice)
                            put("pGap", ev.predikGap)
                            put("pPhase", ev.predikPhase)
                            put("pRem", ev.predikRemMs)
                            put("v5Phase", lastObsV5Phase)
                            put("pTab", lastObsTabSeconds)
                            put("pSync", lastObsSynced)
                            if (obsFresh && obs.multUp > 1.01) put("mUp", obs.multUp)
                            if (obsFresh && obs.multDown > 1.01) put("mDn", obs.multDown)
                            if (obsFresh && obs.targetPrice > 0.0) put("pTgt", obs.targetPrice)
                            if (obsFresh && obs.recentOutcomes.isNotEmpty()) put("pRec", obs.recentOutcomes)
                            if (v5Dec != null) {
                                put("v5Act", v5Dec.action.name)
                                put("v5Side", v5Dec.side.name)
                                put("v5Mausam", v5Dec.mausam.name)
                                put("v5Stage", v5Dec.sequenceStage.name)
                                put("v5Reason", v5Dec.primaryReason)
                            }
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

    // -------------------------------------------------------------------------
    // VAL OS v5.0 Hot-Path Execution, Challenger Shadow & Settlement Tracking
    // -------------------------------------------------------------------------

    private fun buildCurrentV5PredikMeta(nowWallMs: Long): VisualSpikeArchive.PredikMeta {
        val obs = featureRecorder?.getPredikObservation()
        val fresh = obs?.isFresh() == true
        val rem = if (fresh && lastObsV5Phase == "PREDICT" && lastObsLockEpochMs > 0L) {
            (lastObsLockEpochMs - nowWallMs).coerceAtLeast(-5_000L)
        } else {
            obs?.remainingMs ?: -1L
        }
        val mausamName = controlV5?.getCurrentMausam(nowWallMs)?.name ?: "CLEAR"
        return VisualSpikeArchive.PredikMeta(
            roundId = obs?.roundId?.ifBlank { "NO_ROUND" } ?: "NO_ROUND",
            tabSeconds = lastObsTabSeconds,
            phase = if (fresh) lastObsV5Phase else "UNKNOWN",
            remainingToLockMs = if (fresh) rem else -1L,
            lockEpochMs = if (fresh) lastObsLockEpochMs else 0L,
            settlePrice = if (fresh && lastObsTargetPx > 0.0) lastObsTargetPx else Double.NaN,
            livePrice = if (fresh && obs != null && obs.price > 0.0) obs.price else Double.NaN,
            poolInr = if (fresh) lastObsPoolInr else 0.0,
            upMultiplier = if (fresh) lastObsMultUp else 0.0,
            downMultiplier = if (fresh) lastObsMultDown else 0.0,
            recentDots = if (fresh) lastObsRecent else "",
            mausam = mausamName,
            synced = fresh && lastObsSynced,
            updatedAtMs = obs?.updatedWallMs ?: 0L
        )
    }

    private fun buildCurrentV5PredikRoundSnapshot(nowWallMs: Long): ControlEngineV5.PredikRoundSnapshot {
        val obs = featureRecorder?.getPredikObservation()
        val fresh = obs?.isFresh() == true
        val rem = if (fresh && lastObsV5Phase == "PREDICT" && lastObsLockEpochMs > 0L) {
            (lastObsLockEpochMs - nowWallMs).coerceAtLeast(-5_000L)
        } else {
            obs?.remainingMs ?: -1L
        }
        return ControlEngineV5.PredikRoundSnapshot(
            roundId = obs?.roundId?.ifBlank { "NO_ROUND" } ?: "NO_ROUND",
            tabSeconds = lastObsTabSeconds,
            phase = if (fresh) lastObsV5Phase else "UNKNOWN",
            remainingToLockMs = if (fresh) rem else -1L,
            lockEpochMs = if (fresh) lastObsLockEpochMs else 0L,
            settlePrice = if (fresh) lastObsTargetPx else 0.0,
            livePrice = if (fresh && obs != null) obs.price else 0.0,
            poolInr = if (fresh) lastObsPoolInr else 0.0,
            upMultiplier = if (fresh) lastObsMultUp else 0.0,
            downMultiplier = if (fresh) lastObsMultDown else 0.0,
            synced = fresh && lastObsSynced,
            updatedAtMs = obs?.updatedWallMs ?: 0L
        )
    }

    private fun runV5CycleFromFeed(snapshot: MultiExchangeFeed.MarketSnapshot): ControlEngineV5.Decision? {
        val ctrl = controlV5 ?: return null
        val feed = marketFeed ?: return null
        val rec = featureRecorder
        val archive = visualArchive
        val chal = challengerLab
        val nowMs = snapshot.tsMs

        return runCatching {
            val candles = feed.getControlCandle1sListV5(60)
            if (!v5CandlesSeeded && candles.isNotEmpty()) {
                for (c in candles) ctrl.pushCandle1s(c)
                v5CandlesSeeded = true
            } else if (candles.isNotEmpty()) {
                val tail = if (candles.size >= 2) candles.subList(candles.size - 2, candles.size) else candles
                for (c in tail) ctrl.pushCandle1s(c)
            }

            val mtf = feed.getMultiTimeframeSnapshotV5(nowMs)
            val vis = archive?.getLatestVisualSnapshot() ?: ControlEngineV5.VisualSnapshot(updatedAtMs = nowMs)
            val flow = feed.getOrderFlowSnapshotV5(
                aggrDisplayPrice = Double.NaN,
                spikeSideHint = vis.visualSpikeSide
            )
            val predikSnap = buildCurrentV5PredikRoundSnapshot(nowMs)

            ctrl.updateMultiTimeframe(mtf)
            ctrl.updateOrderFlow(flow)
            ctrl.updateVisualSnapshot(vis)
            ctrl.updatePredikRound(predikSnap)

            val decision = ctrl.evaluate(nowMs)
            rec?.updateMausamV5(decision.mausam.name)
            archive?.updateRawTelemetry(feed.getRawTelemetryV5())
            archive?.updatePredikMeta(buildCurrentV5PredikMeta(nowMs))

            // Record unified ms clock samples during PREDICT phase for ChallengerLabEngine
            if (chal != null && predikSnap.phase == "PREDICT" && predikSnap.lockEpochMs > 0L &&
                predikSnap.roundId.isNotBlank() && predikSnap.roundId != "NO_ROUND"
            ) {
                chal.recordClockEvent(
                    roundId = predikSnap.roundId,
                    streamType = ChallengerLabEngine.StreamType.BOOK,
                    eventTsMs = nowMs,
                    lockEpochMs = predikSnap.lockEpochMs,
                    valueA = snapshot.primaryBook.obi20,
                    valueB = snapshot.primaryBook.spread,
                    valueC = snapshot.ofiZScore
                )
                val lastC = candles.lastOrNull()
                if (lastC != null) {
                    val sideH = when {
                        lastC.close > lastC.open -> 1
                        lastC.close < lastC.open -> -1
                        else -> 0
                    }
                    chal.recordClockEvent(
                        roundId = predikSnap.roundId,
                        streamType = ChallengerLabEngine.StreamType.CANDLE_1S,
                        eventTsMs = nowMs,
                        lockEpochMs = predikSnap.lockEpochMs,
                        valueA = lastC.close - lastC.open,
                        valueB = lastC.volumeUsd,
                        valueC = lastC.cvdEnd,
                        sideHint = sideH
                    )
                }
            }

            if (decision.isFinalAtTrigger && decision.roundId.isNotBlank() && decision.roundId != "NO_ROUND") {
                handleFinalV5Decision(decision, snapshot, candles.lastOrNull(), vis)
            }
            decision
        }.getOrNull()
    }

    private fun handleFinalV5Decision(
        decision: ControlEngineV5.Decision,
        snapshot: MultiExchangeFeed.MarketSnapshot?,
        latestCandle: ControlEngineV5.Candle1s?,
        vis: ControlEngineV5.VisualSnapshot
    ) {
        val chal = challengerLab
        var shadowCall: ChallengerLabEngine.ShadowCall? = null

        val shouldEvalChallenger = synchronized(roundTrackLock) {
            val rec = getOrCreateActiveRoundLocked(decision.roundId)
            val alreadyCalled = rec.challengerCall != null
            rec.decisionSide = decision.side.name
            rec.decisionAction = decision.action.name
            rec.decisionLocked = decision.locked
            rec.mausam = decision.mausam.name
            if (decision.lockEpochMs > 0L) {
                rec.lockEpochMs = decision.lockEpochMs
                rec.decisionRelToLockMs = decision.timestampMs - decision.lockEpochMs
            } else {
                rec.decisionRelToLockMs = -decision.remainingToLockMs
            }
            !alreadyCalled
        }

        if (shouldEvalChallenger && chal != null) {
            val bn = snapshot?.binancePrice ?: 0.0
            val byb = snapshot?.venuePrices?.get("bb") ?: 0.0
            val leadGap = if (bn > 0.0 && byb > 0.0) bn - byb else 0.0
            val wickRatio = if (latestCandle != null && latestCandle.range > 0.0) {
                (latestCandle.upperWick + latestCandle.lowerWick) / latestCandle.range
            } else 0.0
            val bookImb = snapshot?.primaryBook?.obi20 ?: 0.0
            shadowCall = chal.evaluateFromControlDecision(
                decision = decision,
                crossExchangeLeadGapUsd = leadGap,
                wickChopRatio = wickRatio,
                bookImbalance = bookImb,
                tapeGlowDensity = vis.tapeGlowDensity,
                cutoffTsMs = decision.timestampMs
            )
            synchronized(roundTrackLock) {
                trackedV5Rounds[decision.roundId]?.challengerCall = shadowCall
            }
        }

        if (decision.action == ControlEngineV5.Action.UP || decision.action == ControlEngineV5.Action.DOWN) {
            if (autoSnapOnLock) {
                VALAccessibilityService.instance?.captureFrameNow("T_MINUS_2S")
            }
        }
    }

    private fun onV5PredikDomUpdate(
        roundId: String,
        v5Phase: String,
        remainingMs: Long,
        lockEpochMs: Long,
        targetPrice: Double,
        livePrice: Double,
        poolInr: Double,
        multUp: Double,
        multDown: Double,
        recentDots: String,
        tabSeconds: Int,
        wrongTab: Boolean,
        synced: Boolean,
        nowWallMs: Long
    ) {
        val archive = visualArchive
        val ctrl = controlV5
        val rec = featureRecorder

        archive?.updatePredikMeta(
            VisualSpikeArchive.PredikMeta(
                roundId = roundId.ifBlank { "NO_ROUND" },
                tabSeconds = tabSeconds,
                phase = v5Phase,
                remainingToLockMs = remainingMs,
                lockEpochMs = lockEpochMs,
                settlePrice = if (targetPrice > 0.0) targetPrice else Double.NaN,
                livePrice = if (livePrice > 0.0) livePrice else Double.NaN,
                poolInr = poolInr,
                upMultiplier = multUp,
                downMultiplier = multDown,
                recentDots = recentDots,
                mausam = ctrl?.getCurrentMausam(nowWallMs)?.name ?: "CLEAR",
                synced = synced && !wrongTab,
                updatedAtMs = nowWallMs
            )
        )

        // Track round lifecycle & check real synced settlement
        var rolloverToSettle: Triple<String, Double, Double>? = null
        var resultsToSettle: Triple<String, Double, Double>? = null

        if (roundId.isNotBlank() && roundId != "NO_ROUND") {
            synchronized(roundTrackLock) {
                val prevId = lastObservedV5RoundId
                if (prevId.isNotBlank() && prevId != roundId) {
                    val prev = trackedV5Rounds[prevId]
                    if (prev != null && !prev.settled && prev.hadDueling && prev.synced &&
                        prev.tabSeconds == 10 && prev.lockPrice > 0.0 && targetPrice > 0.0 &&
                        abs(targetPrice - prev.lockPrice) < 500.0
                    ) {
                        rolloverToSettle = Triple(prevId, prev.lockPrice, targetPrice)
                    }
                }
                lastObservedV5RoundId = roundId

                val cur = getOrCreateActiveRoundLocked(roundId)
                cur.tabSeconds = tabSeconds
                if (synced && !wrongTab) cur.synced = true
                if (lockEpochMs > 0L) cur.lockEpochMs = lockEpochMs
                if (targetPrice > 0.0) cur.lastTargetPrice = targetPrice
                if (livePrice > 0.0) cur.lastLivePrice = livePrice
                cur.mausam = ctrl?.getCurrentMausam(nowWallMs)?.name ?: cur.mausam

                if (v5Phase == "DUELING") {
                    cur.hadDueling = true
                    if (cur.lockPrice <= 0.0) {
                        cur.lockPrice = if (targetPrice > 0.0) targetPrice else livePrice
                    }
                } else if (v5Phase == "RESULTS" && !cur.settled && cur.synced && cur.tabSeconds == 10) {
                    val lPx = if (cur.lockPrice > 0.0) cur.lockPrice else targetPrice
                    val sPx = if (livePrice > 0.0) livePrice else 0.0
                    if (lPx > 0.0 && sPx > 0.0) {
                        resultsToSettle = Triple(roundId, lPx, sPx)
                    }
                }
            }
        }

        rolloverToSettle?.let { (rId, lPx, sPx) ->
            settleV5RoundInternal(rId, lPx, sPx, synced = true, source = "ROLLOVER_TARGET")
        }
        resultsToSettle?.let { (rId, lPx, sPx) ->
            settleV5RoundInternal(rId, lPx, sPx, synced = true, source = "RESULTS_TICK")
        }

        // Fast-path evaluation right inside t - 2s DOM window
        if (ctrl != null && v5Phase == "PREDICT" && !wrongTab && synced &&
            remainingMs in 1_600L..2_500L && marketFeed != null
        ) {
            runCatching {
                val pSnap = buildCurrentV5PredikRoundSnapshot(nowWallMs)
                ctrl.updatePredikRound(pSnap)
                val dec = ctrl.evaluate(nowWallMs)
                rec?.updateMausamV5(dec.mausam.name)
                if (dec.isFinalAtTrigger && dec.roundId.isNotBlank() && dec.roundId != "NO_ROUND") {
                    val vis = archive?.getLatestVisualSnapshot() ?: ControlEngineV5.VisualSnapshot(updatedAtMs = nowWallMs)
                    val lastC = marketFeed?.getLatestCandle1sV5()
                    handleFinalV5Decision(dec, null, lastC, vis)
                }
            }
        }
    }

    private fun getOrCreateActiveRoundLocked(roundId: String): ActiveV5Round {
        val existing = trackedV5Rounds[roundId]
        if (existing != null) return existing
        val created = ActiveV5Round(roundId = roundId)
        trackedV5Rounds[roundId] = created
        while (trackedV5Rounds.size > MAX_TRACKED_V5_ROUNDS) {
            val firstKey = trackedV5Rounds.entries.iterator().next().key
            trackedV5Rounds.remove(firstKey)
        }
        return created
    }

    private fun settleV5RoundInternal(
        roundId: String,
        lockPrice: Double,
        settlePrice: Double,
        synced: Boolean,
        source: String
    ): Boolean {
        if (!synced || roundId.isBlank() || !lockPrice.isFinite() || !settlePrice.isFinite() ||
            lockPrice <= 0.0 || settlePrice <= 0.0
        ) {
            return false
        }
        val nowMs = System.currentTimeMillis()
        val tracked: ActiveV5Round?
        synchronized(roundTrackLock) {
            if (settledV5Ids.contains(roundId)) return false
            tracked = trackedV5Rounds[roundId]
            tracked?.settled = true
            settledV5Ids.addLast(roundId)
            while (settledV5Ids.size > MAX_SETTLED_IDS) settledV5Ids.removeFirst()
        }

        val ctrlOk = controlV5?.recordRoundResult(roundId, lockPrice, settlePrice, synced, nowMs) == true
        val chalOk = challengerLab?.recordRoundResult(roundId, lockPrice, settlePrice, synced, nowMs) == true

        val actualSide = when {
            settlePrice > lockPrice -> "UP"
            settlePrice < lockPrice -> "DOWN"
            else -> "PUSH"
        }
        val predSide = tracked?.decisionSide ?: "NONE"
        val outcome = when {
            tracked == null || (tracked.decisionAction != "UP" && tracked.decisionAction != "DOWN") -> "SKIP"
            actualSide == "PUSH" -> "PUSH"
            actualSide == predSide -> "WIN"
            else -> "LOSS"
        }
        val mausam = tracked?.mausam ?: (controlV5?.getCurrentMausam(nowMs)?.name ?: "CLEAR")

        visualArchive?.markRoundOutcome(
            roundId = roundId,
            outcome = outcome,
            lockPrice = lockPrice,
            settlePrice = settlePrice,
            predSide = predSide,
            mausam = mausam,
            settledAtMs = nowMs
        )

        val sc = tracked?.challengerCall
        if (sc != null) {
            featureRecorder?.logChallengerRoundV5(
                roundId = roundId,
                lockEpochMs = tracked.lockEpochMs,
                relToLockMs = tracked.decisionRelToLockMs,
                mausam = mausam,
                labSide = sc.side.name,
                mainSide = sc.mainSideRef.name,
                actualSide = actualSide,
                relationToMain = sc.relationToMain.name,
                zoneId = sc.matchedZoneId,
                zoneStage = sc.matchedZoneStage.name,
                confidencePct = sc.confidencePct,
                similarityPct = sc.similarityPct,
                similarCount = sc.similarCount,
                blockedLeaks = sc.blockedFutureLeakEvents,
                isVerified90 = sc.isVerified90Signal,
                reason = sc.reason,
                tsMs = nowMs
            )
        }

        val evt = JSONObject().apply {
            put("roundId", roundId)
            put("outcome", outcome)
            put("predSide", predSide)
            put("actualSide", actualSide)
            put("lockPrice", lockPrice)
            put("settlePrice", settlePrice)
            put("moveUsd", Math.round((settlePrice - lockPrice) * 100.0) / 100.0)
            put("mausam", mausam)
            put("source", source)
            put("ctrlRecorded", ctrlOk)
            put("chalRecorded", chalOk)
            put("settledAtMs", nowMs)
        }.toString()
        lastV5RoundEventJson = evt
        runCatching { onV5RoundSettled?.invoke(evt) }
        return ctrlOk || chalOk || source == "MANUAL" || outcome != "SKIP"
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
                val vis = visualArchive?.getLatestVisualSnapshot()
                val chalCall = challengerLab?.getLastShadowCall()
                val mausam = controlV5?.getCurrentMausam()?.name ?: "CLEAR"
                val nowMs = System.currentTimeMillis()
                val relMs = if (lastObsLockEpochMs > 0L) nowMs - lastObsLockEpochMs else 0L
                rec.saveForensicSnapshot(
                    roundId = roundId,
                    eventType = eventType,
                    imageBase64 = imgB64,
                    stateJson = stateJson,
                    summary = summary,
                    actualDir = actualDir,
                    signalDir = signalDir,
                    isWin = isWin,
                    mausam = mausam,
                    relToLockMs = relMs,
                    lockEpochMs = lastObsLockEpochMs,
                    synced = lastObsSynced,
                    tabSeconds = lastObsTabSeconds,
                    visSpeedPx = vis?.visualSpikeSpeedPxPerSec ?: 0.0,
                    tapeScrollNorm = vis?.tapeScrollSpeedNorm ?: 0.0,
                    challengerSide = chalCall?.side?.name ?: "NONE",
                    challengerZoneId = chalCall?.matchedZoneId ?: ""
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
            if (featureRecorder == null || formulaLab == null || marketFeed == null ||
                controlV5 == null || visualArchive == null || challengerLab == null ||
                keepAwakeManager == null
            ) {
                initPredikLab()
            } else {
                VALAccessibilityService.onPredikObservation = predikObsHandler
                VALAccessibilityService.onScreenFrame = v5ScreenFrameHandler
                VALAccessibilityService.onPredikTabWarning = v5TabWarningHandler
                runCatching { featureRecorder?.start() }
                runCatching { formulaLab?.start() }
                runCatching { keepAwakeManager?.start() }
                runCatching { marketFeed?.start() }
                predikFeedRunning = marketFeed?.isRunning() == true
            }
        } else {
            runCatching { marketFeed?.stop() }
            runCatching { keepAwakeManager?.setAutoDetected(false) }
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
        if (VALAccessibilityService.onScreenFrame === v5ScreenFrameHandler) {
            VALAccessibilityService.onScreenFrame = null
        }
        if (VALAccessibilityService.onPredikTabWarning === v5TabWarningHandler) {
            VALAccessibilityService.onPredikTabWarning = null
        }
        runCatching { marketFeed?.stop() }
        runCatching { visualArchive?.release() }
        visualArchive = null
        runCatching { challengerLab?.release() }
        challengerLab = null
        runCatching { keepAwakeManager?.release() }
        keepAwakeManager = null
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
            projectionEnabled && predikFeedRunning -> "v5.0 Mesh :8001 + Vision + Control + Archive"
            projectionEnabled -> "v5.0 Mesh :8001 + Screen Vision Active"
            predikFeedRunning -> "v5.0 Mesh :8001 + Control + Challenger Active"
            else -> "v5.0 Mesh :8001 + Predik Lab Paused"
        }

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("VAL OS v5.0 — Predik Control")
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
                        put("version", "5.0")
                        put("node", "VAL-OS-Pad2")
                        put("accessibility", VALAccessibilityService.instance != null)
                        put("notifications", VALNotificationService.instance != null)
                        put("predikLab", predikFeedRunning)
                        put("predikFeedValid", lastFeedValid)
                        put("extraVenues", lastExtraVenuesConnected)
                        put("settlePx", lastSettlePrice)
                        put("predikV5Phase", lastObsV5Phase)
                        put("predikTabSeconds", lastObsTabSeconds)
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
                // VAL OS v5.0 Mesh endpoints
                uri == "/predik/v5/status" -> {
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getV5StatusJson()))
                }
                uri == "/predik/v5/scoreboard" -> {
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getV5ScoreboardJson()))
                }
                uri == "/predik/v5/challenger" -> {
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getV5ChallengerJson()))
                }
                uri == "/predik/v5/challenger_history" -> {
                    val lim = queryInt(session, "limit", 200)
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getV5ChallengerHistoryJson(lim)))
                }
                uri == "/predik/v5/archive" -> {
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getV5ArchiveStatusJson()))
                }
                uri == "/predik/v5/archived_rounds" -> {
                    val lim = queryInt(session, "limit", 100)
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getV5ArchivedRoundsJson(lim)))
                }
                uri == "/predik/v5/keepawake" -> {
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getV5KeepAwakeJson()))
                }
                uri == "/predik/v5/capture" -> {
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getV5CaptureStatsJson()))
                }
                uri == "/predik/v5/storage" -> {
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getV5StorageHealthJson()))
                }
                uri == "/predik/v5/mausam" -> {
                    val m = session.parameters?.get("m")?.firstOrNull() ?: "CLEAR"
                    val lim = queryInt(session, "limit", 200)
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", getV5RoundsByMausamJson(m, lim)))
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
