package com.`val`.liveshell

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.ArrayDeque
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.round
import kotlin.math.sqrt

/**
 * VAL OS v5.0 — Persistent microstructure recorder & zero-auto-delete archive DB (SQLite WAL).
 *
 * Preserves full Build #34 API compatibility while adding:
 * - Zero auto-delete lock: never deletes screenshots, forensics, rounds, anomalies,
 *   or snapshots while edge80Achieved == false (low-space warning only via StatFs).
 * - Unified ms clock columns (lock_epoch_ms, rel_to_lock_ms), mausam tags,
 *   sync/tab flags, visual spike/tape speed fields, and Binance MTF stats.
 * - Standalone `challenger_shadow` append-only audit table for SHADOW / LAB tracking.
 * - Native v5.0 adapters for ControlEngineV5 & VisualSpikeArchive.
 */
class FeatureRecorder(
    private val context: Context
) {
    data class PredikObs(
        val price: Double = 0.0,
        val phase: String = "UNKNOWN",
        val remainingMs: Long = -1L,
        val poolUp: Double = 0.0,
        val poolDown: Double = 0.0,
        val roundId: String = "",
        val updatedWallMs: Long = 0L,
        val updatedElapsedMs: Long = 0L,
        val multUp: Double = 0.0,
        val multDown: Double = 0.0,
        val recentOutcomes: String = "",
        val targetPrice: Double = 0.0,
        // v5.0 trailing optional fields (preserves Build #34 callers)
        val tabSeconds: Int = 10,
        val synced: Boolean = false,
        val lockEpochMs: Long = 0L
    ) {
        fun isFresh(nowElapsed: Long = SystemClock.elapsedRealtime(), maxAgeMs: Long = 2_500L): Boolean =
            price > 0.0 && updatedElapsedMs > 0L && (nowElapsed - updatedElapsedMs) <= maxAgeMs
    }

    data class RecorderEvent(
        val anomalyScore: Double,
        val anomalyTag: String,
        val anomalySummary: String,
        val isWeekend: Boolean,
        val istHour: Int,
        val predikPrice: Double,
        val predikGap: Double,
        val predikPhase: String,
        val predikRemMs: Long
    )

    data class RoundRecord(
        val roundId: String,
        val startTs: Long,
        val lockTs: Long,
        val settleTs: Long,
        val source: String,
        val isWeekend: Boolean,
        val istHour: Int,
        val lockPx: Double,
        val predikLockPx: Double,
        val settlePx: Double,
        val predikSettlePx: Double,
        val actualDir: String,
        val feedValid: Boolean,
        val signalDir: String,
        val signalScore: Double,
        val signalReason: String,
        val formulaId: String,
        val isWin: Int, // 1 = win, 0 = loss, -1 = skip/flat/pending
        val poolUp: Double,
        val poolDown: Double,
        val payoutMult: Double,
        val featuresJson: String,
        val multUp: Double = 0.0,
        val multDown: Double = 0.0,
        val evUp: Double = 0.0,
        val evDown: Double = 0.0,
        val breakdownJson: String = "{}",
        val snapshotPath: String = "",
        val recentOutcomes: String = "",
        // v5.0 trailing optional fields
        val mausam: String = "CLEAR",
        val relToLockMs: Long = -2_000L,
        val synced: Boolean = true,
        val tabSeconds: Int = 10,
        val visualSpeedPx: Double = 0.0,
        val visualRetrace: Double = 0.0,
        val tapeScrollNorm: Double = 0.0,
        val challengerSide: String = "NONE",
        val challengerZoneId: String = "",
        val challengerRelation: String = ""
    )

    private data class QueuedSnapshot(
        val snap: MultiExchangeFeed.MarketSnapshot,
        val event: RecorderEvent,
        val rawJson: String,
        val triggerAnomaly: Boolean,
        val multUp: Double,
        val multDown: Double,
        val targetPrice: Double,
        val mausam: String,
        val relToLockMs: Long,
        val tabSeconds: Int,
        val visSpeedPx: Double,
        val visRetrace: Double,
        val tapeScrollNorm: Double
    )

    private data class PendingAnomaly(
        val rowId: Long,
        val tsMs: Long,
        val settlePx: Double
    )

    private class RollingStats(private val maxCount: Long = 144_000L) {
        var count: Long = 0L
            private set
        var mean: Double = 0.0
            private set
        private var m2: Double = 0.0

        fun add(value: Double) {
            if (!value.isFinite()) return
            if (count < maxCount) {
                count++
                val delta = value - mean
                mean += delta / count
                val delta2 = value - mean
                m2 += delta * delta2
            } else {
                val alpha = 1.0 / maxCount.toDouble()
                val diff = value - mean
                mean += alpha * diff
                m2 = (1.0 - alpha) * (m2 + alpha * diff * diff)
            }
        }

        fun std(): Double {
            if (count < 2L) return 0.0
            val denom = if (count < maxCount) (count - 1L).toDouble() else maxCount.toDouble()
            return sqrt(max(0.0, m2 / denom))
        }

        fun zScore(value: Double, minSamples: Long = 120L, minStd: Double = 1.0): Double {
            if (!value.isFinite() || count < minSamples) return 0.0
            val s = max(std(), minStd)
            return (value - mean) / s
        }

        fun reset() {
            count = 0L
            mean = 0.0
            m2 = 0.0
        }
    }

    companion object {
        private const val TAG = "FeatureRecorder"
        private const val DB_FILE_NAME = "predik_lab.db"
        private const val FLUSH_INTERVAL_MS = 1_000L
        private const val PRUNE_INTERVAL_MIN = 10L
        private const val MAX_QUEUE_SIZE = 240
        private const val ANOMALY_COOLDOWN_MS = 2_500L
        private const val ANOMALY_RESOLVE_MS = 10_000L

        // Retention constants apply ONLY if autoDeleteEnabled is explicitly unlocked after ~80% edge
        private const val SNAPSHOT_RETENTION_MS = 48L * 60L * 60L * 1000L
        private const val LONG_RETENTION_MS = 14L * 24L * 60L * 60L * 1000L
        private const val BASELINE_WARMUP_MS = 10L * 60L * 60L * 1000L
        private const val MAX_FORENSIC_ITEMS = 200
        private const val LOW_FREE_SPACE_WARN_BYTES = 1_500L * 1024L * 1024L // 1.5 GB warn only
        private val IST_TZ: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")

        private fun safeNum(v: Double): Double = if (v.isFinite()) v else 0.0
        private fun round2(v: Double): Double = if (v.isFinite()) round(v * 100.0) / 100.0 else 0.0
        private fun round4(v: Double): Double = if (v.isFinite()) round(v * 10_000.0) / 10_000.0 else 0.0

        fun stripImageDataUrl(raw: String): Pair<String, String> {
            val trimmed = raw.trim()
            if (trimmed.startsWith("data:", ignoreCase = true)) {
                val comma = trimmed.indexOf(',')
                if (comma > 5) {
                    val header = trimmed.substring(5, comma).lowercase()
                    val mime = header.substringBefore(';').ifBlank { "image/jpeg" }
                    return Pair(trimmed.substring(comma + 1).trim(), mime)
                }
            }
            val mime = when {
                trimmed.startsWith("/9j/") -> "image/jpeg"
                trimmed.startsWith("iVBOR") -> "image/png"
                trimmed.startsWith("UklGR") -> "image/webp"
                else -> "image/jpeg"
            }
            return Pair(trimmed, mime)
        }
    }

    private val started = AtomicBoolean(false)
    private val dbLock = Any()
    private val queueLock = Any()
    private val statsLock = Any()

    private var db: SQLiteDatabase? = null
    private var dbFile: File? = null
    private var executor: ScheduledExecutorService? = null

    private val snapshotQueue = ArrayDeque<QueuedSnapshot>()
    private val roundQueue = ArrayDeque<RoundRecord>()
    private val pendingAnomalies = ArrayDeque<PendingAnomaly>()

    private val burstStats = RollingStats()
    private val liqStats = RollingStats()
    private val pullStats = RollingStats()
    private val gapStats = RollingStats()

    // v5.0 Archive safety locks (STRICT zero auto-delete until audited ~80% edge)
    @Volatile private var autoDeleteEnabled: Boolean = false
    @Volatile private var edge80Achieved: Boolean = false
    @Volatile private var lastPruneStatus: String = "ZERO_AUTO_DELETE_LOCK"
    @Volatile private var activeMausam: String = "CLEAR"
    @Volatile private var latestVisualSpeedPx: Double = 0.0
    @Volatile private var latestVisualRetrace: Double = 0.0
    @Volatile private var latestTapeScrollNorm: Double = 0.0
    @Volatile private var latestVisualUpdatedWallMs: Long = 0L

    @Volatile private var predikObs: PredikObs = PredikObs()
    @Volatile private var lastAnomalyElapsedMs: Long = 0L
    @Volatile private var lastAnomalyTag: String = "NONE"
    @Volatile private var lastAnomalySummary: String = ""
    @Volatile private var lastAnomalyScore: Double = 0.0
    @Volatile private var lastExtraConn: Int = 0

    private val writtenSnapshots = AtomicLong(0L)
    private val droppedSnapshots = AtomicLong(0L)
    private val anomalyCountSession = AtomicLong(0L)
    private val roundsLoggedSession = AtomicLong(0L)
    private val challengerLoggedSession = AtomicLong(0L)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "VAL-RecorderDB").apply { isDaemon = true }
        }
        executor = exec
        exec.execute {
            try {
                openDatabase()
                warmupBaseline()
            } catch (t: Throwable) {
                Log.e(TAG, "DB init failed", t)
            }
        }
        exec.scheduleAtFixedRate({
            if (!started.get()) return@scheduleAtFixedRate
            try {
                flushAll()
            } catch (t: Throwable) {
                Log.e(TAG, "DB flush failed", t)
            }
        }, FLUSH_INTERVAL_MS, FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS)

        exec.scheduleAtFixedRate({
            if (!started.get()) return@scheduleAtFixedRate
            try {
                pruneOldRows()
            } catch (t: Throwable) {
                Log.e(TAG, "DB prune check failed", t)
            }
        }, PRUNE_INTERVAL_MIN, PRUNE_INTERVAL_MIN, TimeUnit.MINUTES)
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        try {
            flushAll()
        } catch (_: Throwable) {
        }
        executor?.shutdownNow()
        executor = null
        synchronized(dbLock) {
            try {
                db?.close()
            } catch (_: Throwable) {
            }
            db = null
        }
    }

    fun getDbFilePath(): String = dbFile?.absolutePath ?: ""

    fun getSnapshotsDir(): File = resolveWritableSubDir("snapshots")

    // -------------------------------------------------------------------------
    // VAL OS v5.0 Archive Locks, Context Caches & Adapters
    // -------------------------------------------------------------------------

    fun setEdge80Achieved(achieved: Boolean) {
        edge80Achieved = achieved
        if (!achieved && autoDeleteEnabled) {
            autoDeleteEnabled = false
            lastPruneStatus = "LOCKED_EDGE80_REVOKED"
        }
    }

    /**
     * Strictly blocks enabling auto-delete before audited ~80% edge is achieved.
     */
    fun setAutoDeleteEnabled(enabled: Boolean): Boolean {
        if (enabled && !edge80Achieved) {
            autoDeleteEnabled = false
            lastPruneStatus = "BLOCKED_BEFORE_EDGE80"
            return false
        }
        autoDeleteEnabled = enabled
        lastPruneStatus = if (enabled) "ENABLED_POST_EDGE80" else "ZERO_AUTO_DELETE_LOCK"
        return true
    }

    fun isAutoDeleteEnabled(): Boolean = autoDeleteEnabled

    fun updateMausamV5(mausam: String) {
        if (mausam.isNotBlank()) {
            activeMausam = mausam.uppercase()
        }
    }

    fun updateVisualStateV5(vis: ControlEngineV5.VisualSnapshot) {
        if (!vis.available) return
        latestVisualSpeedPx = safeNum(vis.visualSpikeSpeedPxPerSec)
        latestVisualRetrace = safeNum(vis.visualRetractionRatio)
        latestTapeScrollNorm = safeNum(vis.tapeScrollSpeedNorm)
        latestVisualUpdatedWallMs = vis.updatedAtMs
    }

    fun getPredikMetaV5(nowWallMs: Long = System.currentTimeMillis()): VisualSpikeArchive.PredikMeta {
        val obs = predikObs
        val fresh = obs.isFresh()
        val liveRem = if (fresh && obs.phase == "PREDICT" && obs.lockEpochMs > 0L) {
            (obs.lockEpochMs - nowWallMs).coerceAtLeast(-5_000L)
        } else {
            obs.remainingMs
        }
        return VisualSpikeArchive.PredikMeta(
            roundId = obs.roundId.ifBlank { "NO_ROUND" },
            tabSeconds = obs.tabSeconds,
            phase = obs.phase,
            remainingToLockMs = if (fresh) liveRem else -1L,
            lockEpochMs = if (fresh) obs.lockEpochMs else 0L,
            settlePrice = if (fresh && obs.targetPrice > 0.0) obs.targetPrice else Double.NaN,
            livePrice = if (fresh && obs.price > 0.0) obs.price else Double.NaN,
            poolInr = if (fresh) (obs.poolUp + obs.poolDown) else 0.0,
            upMultiplier = if (fresh) obs.multUp else 0.0,
            downMultiplier = if (fresh) obs.multDown else 0.0,
            recentDots = obs.recentOutcomes,
            mausam = activeMausam,
            synced = fresh && obs.synced,
            updatedAtMs = obs.updatedWallMs
        )
    }

    fun getPredikRoundSnapshotV5(nowWallMs: Long = System.currentTimeMillis()): ControlEngineV5.PredikRoundSnapshot {
        val obs = predikObs
        val fresh = obs.isFresh()
        val liveRem = if (fresh && obs.phase == "PREDICT" && obs.lockEpochMs > 0L) {
            (obs.lockEpochMs - nowWallMs).coerceAtLeast(-5_000L)
        } else {
            obs.remainingMs
        }
        return ControlEngineV5.PredikRoundSnapshot(
            roundId = obs.roundId.ifBlank { "NO_ROUND" },
            tabSeconds = obs.tabSeconds,
            phase = obs.phase,
            remainingToLockMs = if (fresh) liveRem else -1L,
            lockEpochMs = if (fresh) obs.lockEpochMs else 0L,
            settlePrice = if (fresh) obs.targetPrice else 0.0,
            livePrice = if (fresh) obs.price else 0.0,
            poolInr = if (fresh) (obs.poolUp + obs.poolDown) else 0.0,
            upMultiplier = if (fresh) obs.multUp else 0.0,
            downMultiplier = if (fresh) obs.multDown else 0.0,
            synced = fresh && obs.synced,
            updatedAtMs = obs.updatedWallMs
        )
    }

    fun logChallengerRoundV5(
        roundId: String,
        lockEpochMs: Long,
        relToLockMs: Long,
        mausam: String,
        labSide: String,
        mainSide: String,
        actualSide: String,
        relationToMain: String,
        zoneId: String,
        zoneStage: String,
        confidencePct: Double,
        similarityPct: Double,
        similarCount: Int,
        blockedLeaks: Int,
        isVerified90: Boolean,
        snapshotPath: String = "",
        reason: String = "",
        tsMs: Long = System.currentTimeMillis()
    ) {
        if (roundId.isBlank()) return
        val exec = executor ?: return
        challengerLoggedSession.incrementAndGet()
        exec.execute {
            synchronized(dbLock) {
                val database = db ?: return@execute
                try {
                    val cv = ContentValues().apply {
                        put("round_id", roundId)
                        put("ts_ms", tsMs)
                        put("lock_epoch_ms", lockEpochMs)
                        put("rel_to_lock_ms", relToLockMs)
                        put("mausam", mausam.ifBlank { activeMausam }.uppercase())
                        put("lab_side", labSide.uppercase())
                        put("main_side", mainSide.uppercase())
                        put("actual_side", actualSide.uppercase())
                        put("relation_to_main", relationToMain.uppercase())
                        put("zone_id", zoneId)
                        put("zone_stage", zoneStage)
                        put("confidence_pct", safeNum(confidencePct))
                        put("similarity_pct", safeNum(similarityPct))
                        put("similar_count", similarCount)
                        put("blocked_leaks", blockedLeaks)
                        put("is_verified_90", if (isVerified90) 1 else 0)
                        put("snapshot_path", snapshotPath)
                        put("reason", reason.take(240))
                    }
                    database.insert("challenger_shadow", null, cv)
                } catch (t: Throwable) {
                    Log.w(TAG, "challenger_shadow insert failed", t)
                }
            }
        }
    }

    fun getStorageHealthJson(): JSONObject {
        val dir = getSnapshotsDir()
        val freeBytes = try {
            StatFs(dir.absolutePath).availableBytes
        } catch (_: Throwable) {
            -1L
        }
        val lowWarn = freeBytes in 0L until LOW_FREE_SPACE_WARN_BYTES
        return JSONObject().apply {
            put("dbPath", getDbFilePath())
            put("snapshotsDir", dir.absolutePath)
            put("dbSizeMb", round2(getDatabaseSizeMb()))
            put("freeBytes", freeBytes)
            put("freeGb", if (freeBytes >= 0L) round2(freeBytes / (1024.0 * 1024.0 * 1024.0)) else -1.0)
            put("lowSpaceWarning", lowWarn)
            put("autoDeleteEnabled", autoDeleteEnabled)
            put("edge80Achieved", edge80Achieved)
            put("pruneStatus", lastPruneStatus)
        }
    }

    // -------------------------------------------------------------------------
    // Core Observation & Snapshot Recording
    // -------------------------------------------------------------------------

    fun updatePredikObservation(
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
        lockEpochMs: Long = 0L
    ) {
        val cleanPx = if (price.isFinite() && price > 0.0) price else 0.0
        val cleanUp = if (poolUp.isFinite() && poolUp >= 0.0) poolUp else 0.0
        val cleanDn = if (poolDown.isFinite() && poolDown >= 0.0) poolDown else 0.0
        val cleanMUp = if (multUp.isFinite() && multUp > 1.0) multUp else 0.0
        val cleanMDn = if (multDown.isFinite() && multDown > 1.0) multDown else 0.0
        val cleanTarget = if (targetPrice.isFinite() && targetPrice > 0.0) targetPrice else 0.0
        val normPhase = phase.ifBlank { "UNKNOWN" }.uppercase()
        val nowWall = System.currentTimeMillis()
        val cleanLockEpoch = when {
            lockEpochMs > 0L -> lockEpochMs
            remainingMs >= 0L && normPhase == "PREDICT" -> nowWall + remainingMs
            else -> 0L
        }
        val effectiveSynced = synced && cleanPx > 0.0 && normPhase != "UNKNOWN"

        predikObs = PredikObs(
            price = cleanPx,
            phase = normPhase,
            remainingMs = remainingMs,
            poolUp = cleanUp,
            poolDown = cleanDn,
            roundId = roundId,
            updatedWallMs = nowWall,
            updatedElapsedMs = SystemClock.elapsedRealtime(),
            multUp = cleanMUp,
            multDown = cleanMDn,
            recentOutcomes = recentOutcomes.take(64),
            targetPrice = cleanTarget,
            tabSeconds = tabSeconds,
            synced = effectiveSynced,
            lockEpochMs = cleanLockEpoch
        )
    }

    fun getPredikObservation(): PredikObs = predikObs

    fun recordSnapshot(snap: MultiExchangeFeed.MarketSnapshot): RecorderEvent {
        val nowElapsed = SystemClock.elapsedRealtime()
        val cal = Calendar.getInstance(IST_TZ).apply { timeInMillis = snap.tsMs }
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val isWeekend = (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY)
        val istHour = cal.get(Calendar.HOUR_OF_DAY)

        val obs = predikObs
        val obsFresh = obs.isFresh(nowElapsed)
        val predikPx = if (obsFresh) obs.price else 0.0
        val predikPhase = if (obsFresh) obs.phase else "UNKNOWN"
        val predikRem = if (obsFresh) obs.remainingMs else -1L
        val predikMUp = if (obsFresh) obs.multUp else 0.0
        val predikMDn = if (obsFresh) obs.multDown else 0.0
        val predikTarget = if (obsFresh) obs.targetPrice else 0.0
        val predikTab = if (obsFresh) obs.tabSeconds else 0
        val relToLock = when {
            obsFresh && obs.lockEpochMs > 0L -> snap.tsMs - obs.lockEpochMs
            obsFresh && obs.remainingMs >= 0L -> -obs.remainingMs
            else -> 0L
        }
        val predikGap = if (obsFresh && snap.settlePrice > 0.0) {
            safeNum(obs.price - snap.settlePrice)
        } else 0.0

        val visFresh = (snap.tsMs - latestVisualUpdatedWallMs) <= 2_000L
        val visSpeed = if (visFresh) latestVisualSpeedPx else 0.0
        val visRetrace = if (visFresh) latestVisualRetrace else 0.0
        val tapeScroll = if (visFresh) latestTapeScrollNorm else 0.0
        val mausamNow = activeMausam

        lastExtraConn = snap.extraVenuesConnected

        val burstTotal = safeNum(snap.buyBurst1500 + snap.sellBurst1500)
        val liqTotal = safeNum(snap.liqLongUsd5s + snap.liqShortUsd5s)
        val pullTotal = safeNum(snap.wallPulledBidUsd2s + snap.wallPulledAskUsd2s)

        val tags = ArrayList<String>(4)
        var score = 0.0
        val burstZ: Double
        val liqZ: Double
        val pullZ: Double
        val gapZ: Double

        synchronized(statsLock) {
            burstZ = burstStats.zScore(burstTotal, minSamples = 120L, minStd = 15_000.0)
            liqZ = liqStats.zScore(liqTotal, minSamples = 120L, minStd = 10_000.0)
            pullZ = pullStats.zScore(pullTotal, minSamples = 120L, minStd = 25_000.0)
            gapZ = if (obsFresh) gapStats.zScore(abs(predikGap), minSamples = 80L, minStd = 1.5) else 0.0

            if (snap.feedValid && snap.settlePrice > 0.0) {
                burstStats.add(burstTotal)
                liqStats.add(liqTotal)
                pullStats.add(pullTotal)
                if (obsFresh) gapStats.add(abs(predikGap))
            }
        }

        if (snap.feedValid) {
            if (snap.absorptionFlag != "NONE") {
                tags.add(snap.absorptionFlag)
                score += 2.5
            }
            if (snap.fakeoutFlag != "NONE") {
                tags.add(snap.fakeoutFlag)
                score += 3.0
            }
            if (burstZ >= 3.0) {
                tags.add("BURST_Z")
                score += minScoreBonus(burstZ - 1.0, 3.0)
            }
            if (abs(snap.ofiZScore) >= 2.8) {
                tags.add(if (snap.ofiZScore > 0.0) "OFI_BUY_Z" else "OFI_SELL_Z")
                score += minScoreBonus(abs(snap.ofiZScore) - 1.0, 2.5)
            }
            if (pullTotal >= 150_000.0 || pullZ >= 3.2) {
                tags.add(if (snap.wallPulledBidUsd2s >= snap.wallPulledAskUsd2s) "BID_WALL_PULL" else "ASK_WALL_PULL")
                score += 2.0
            }
            if (liqTotal >= 50_000.0 || liqZ >= 3.5) {
                tags.add(if (snap.liqLongUsd5s >= snap.liqShortUsd5s) "LONG_LIQ_CASCADE" else "SHORT_LIQ_CASCADE")
                score += 2.5
            }
            if (obsFresh && (abs(predikGap) >= 4.0 || gapZ >= 3.0)) {
                tags.add("PREDIK_LEAD_LAG")
                score += 1.5
            }
            if (snap.feedJumpDetected) {
                tags.add("BAD_JUMP")
                score += 2.0
            }
        }

        val tagStr = if (tags.isEmpty()) "NONE" else tags.joinToString(",")
        val summary = if (tags.isEmpty()) {
            ""
        } else {
            "px=${round2(snap.settlePrice)} dCvd3=${snap.cvdDelta3s.toLong()} " +
                "bb1.5=${snap.buyBurst1500.toLong()} sb1.5=${snap.sellBurst1500.toLong()} " +
                "liq5=${liqTotal.toLong()} pull2=${pullTotal.toLong()} " +
                "ofiZ=${round2(snap.ofiZScore)} gap=${round2(predikGap)} m=$mausamNow"
        }

        val shouldInsertAnomaly = tags.isNotEmpty() &&
            score >= 2.0 &&
            (nowElapsed - lastAnomalyElapsedMs) >= ANOMALY_COOLDOWN_MS

        if (shouldInsertAnomaly) {
            lastAnomalyElapsedMs = nowElapsed
            lastAnomalyTag = tagStr
            lastAnomalyScore = round2(score)
            lastAnomalySummary = summary
            anomalyCountSession.incrementAndGet()
        }

        val ev = RecorderEvent(
            anomalyScore = round2(score),
            anomalyTag = tagStr,
            anomalySummary = summary,
            isWeekend = isWeekend,
            istHour = istHour,
            predikPrice = round2(predikPx),
            predikGap = round2(predikGap),
            predikPhase = predikPhase,
            predikRemMs = predikRem
        )

        val rawJson = try {
            snap.toJson().apply {
                put("pPx", ev.predikPrice)
                put("pGap", ev.predikGap)
                put("pPhase", ev.predikPhase)
                put("pRem", ev.predikRemMs)
                put("relMs", relToLock)
                put("pTab", predikTab)
                put("mausam", mausamNow)
                put("visSpd", round2(visSpeed))
                put("visRet", round4(visRetrace))
                put("tapeSpd", round2(tapeScroll))
                if (predikMUp > 1.0) put("mUp", round2(predikMUp))
                if (predikMDn > 1.0) put("mDn", round2(predikMDn))
                if (predikTarget > 0.0) put("pTgt", round2(predikTarget))
                put("wknd", if (ev.isWeekend) 1 else 0)
                put("istH", ev.istHour)
                put("anomS", ev.anomalyScore)
                put("anomT", ev.anomalyTag)
            }.toString()
        } catch (_: Throwable) {
            "{}"
        }

        synchronized(queueLock) {
            while (snapshotQueue.size >= MAX_QUEUE_SIZE) {
                snapshotQueue.removeFirst()
                droppedSnapshots.incrementAndGet()
            }
            snapshotQueue.addLast(
                QueuedSnapshot(
                    snap = snap,
                    event = ev,
                    rawJson = rawJson,
                    triggerAnomaly = shouldInsertAnomaly,
                    multUp = predikMUp,
                    multDown = predikMDn,
                    targetPrice = predikTarget,
                    mausam = mausamNow,
                    relToLockMs = relToLock,
                    tabSeconds = predikTab,
                    visSpeedPx = visSpeed,
                    visRetrace = visRetrace,
                    tapeScrollNorm = tapeScroll
                )
            )
        }

        return ev
    }

    fun enqueueRound(record: RoundRecord) {
        synchronized(queueLock) {
            roundQueue.addLast(record)
        }
        roundsLoggedSession.incrementAndGet()
    }

    /**
     * Saves a forensic screenshot (optional PNG/JPEG Base64) + JSON state sidecar
     * to Documents/VAL_OS/snapshots/ and indexes it in SQLite `forensics`.
     * NEVER auto-deletes while autoDeleteEnabled == false.
     */
    fun saveForensicSnapshot(
        roundId: String,
        eventType: String,
        imageBase64: String,
        stateJson: String,
        summary: String = "",
        actualDir: String = "",
        signalDir: String = "",
        isWin: Int = -1,
        mausam: String = activeMausam,
        relToLockMs: Long = 0L,
        lockEpochMs: Long = 0L,
        synced: Boolean = true,
        tabSeconds: Int = 10,
        visSpeedPx: Double = latestVisualSpeedPx,
        tapeScrollNorm: Double = latestTapeScrollNorm,
        challengerSide: String = "NONE",
        challengerZoneId: String = ""
    ): JSONObject {
        val nowWall = System.currentTimeMillis()
        val dir = getSnapshotsDir()
        val safeRound = roundId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(40).ifBlank { "manual" }
        val safeEvt = eventType.uppercase().replace(Regex("[^A-Z0-9_-]"), "_").take(16).ifBlank { "SNAP" }
        val stem = "${nowWall}_${safeEvt}_${safeRound}"

        var imgPath = ""
        var mimeType = ""
        if (imageBase64.isNotBlank()) {
            try {
                val (cleanB64, mime) = stripImageDataUrl(imageBase64)
                val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
                if (bytes.isNotEmpty()) {
                    val ext = when (mime) {
                        "image/png" -> "png"
                        "image/webp" -> "webp"
                        else -> "jpg"
                    }
                    val imgFile = File(dir, "$stem.$ext")
                    imgFile.writeBytes(bytes)
                    imgPath = imgFile.absolutePath
                    mimeType = mime
                }
            } catch (t: Throwable) {
                Log.w(TAG, "saveForensicSnapshot image write failed", t)
            }
        }

        var jsonPath = ""
        try {
            val sidecar = JSONObject().apply {
                put("ts", nowWall)
                put("roundId", roundId)
                put("eventType", safeEvt)
                put("summary", summary.take(400))
                put("actualDir", actualDir)
                put("signalDir", signalDir)
                put("isWin", isWin)
                put("imgPath", imgPath)
                put("mimeType", mimeType)
                put("mausam", mausam.ifBlank { activeMausam }.uppercase())
                put("relToLockMs", relToLockMs)
                put("lockEpochMs", lockEpochMs)
                put("synced", synced)
                put("tabSeconds", tabSeconds)
                put("visSpeedPx", round2(visSpeedPx))
                put("tapeScrollNorm", round2(tapeScrollNorm))
                put("challengerSide", challengerSide)
                put("challengerZoneId", challengerZoneId)
                put("autoDeleteDisabled", !autoDeleteEnabled)
                val stateObj = runCatching { JSONObject(stateJson) }.getOrNull()
                if (stateObj != null) put("state", stateObj) else put("stateRaw", stateJson.take(4000))
            }
            val jf = File(dir, "$stem.json")
            jf.writeText(sidecar.toString(2), Charsets.UTF_8)
            jsonPath = jf.absolutePath
        } catch (t: Throwable) {
            Log.w(TAG, "saveForensicSnapshot json write failed", t)
        }

        synchronized(dbLock) {
            val database = db
            if (database != null) {
                try {
                    val cv = ContentValues().apply {
                        put("round_id", roundId)
                        put("ts_ms", nowWall)
                        put("event_type", safeEvt)
                        put("img_path", imgPath)
                        put("mime_type", mimeType)
                        put("json_path", jsonPath)
                        put("summary", summary.take(400))
                        put("actual_dir", actualDir)
                        put("signal_dir", signalDir)
                        put("is_win", isWin)
                        put("mausam", mausam.ifBlank { activeMausam }.uppercase())
                        put("rel_to_lock_ms", relToLockMs)
                        put("lock_epoch_ms", lockEpochMs)
                        put("synced", if (synced) 1 else 0)
                        put("tab_seconds", tabSeconds)
                        put("vis_speed_px", safeNum(visSpeedPx))
                        put("tape_scroll_norm", safeNum(tapeScrollNorm))
                        put("challenger_side", challengerSide)
                        put("challenger_zone_id", challengerZoneId)
                    }
                    database.insert("forensics", null, cv)
                    if (imgPath.isNotEmpty() && roundId.isNotBlank()) {
                        val rv = ContentValues().apply { put("snapshot_path", imgPath) }
                        database.update("rounds", rv, "round_id = ?", arrayOf(roundId))
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "forensics db insert failed", t)
                }
            }
        }

        // Strict zero auto-delete lock check
        pruneForensicFilesLocked(dir)

        return JSONObject().apply {
            put("ok", imgPath.isNotEmpty() || jsonPath.isNotEmpty())
            put("roundId", roundId)
            put("eventType", safeEvt)
            put("imgPath", imgPath)
            put("mimeType", mimeType)
            put("jsonPath", jsonPath)
            put("mausam", mausam.ifBlank { activeMausam }.uppercase())
            put("relToLockMs", relToLockMs)
            put("autoDeleteEnabled", autoDeleteEnabled)
            put("ts", nowWall)
        }
    }

    fun attachSnapshotToRound(roundId: String, imgPath: String) {
        if (roundId.isBlank() || imgPath.isBlank()) return
        val exec = executor ?: return
        exec.execute {
            synchronized(dbLock) {
                val database = db ?: return@execute
                try {
                    val cv = ContentValues().apply { put("snapshot_path", imgPath) }
                    database.update("rounds", cv, "round_id = ?", arrayOf(roundId))
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun getRecentForensicsJson(limit: Int = 30): JSONArray {
        val out = JSONArray()
        val safeLim = limit.coerceIn(1, 500)
        synchronized(dbLock) {
            val database = db ?: return out
            try {
                database.rawQuery(
                    "SELECT id, round_id, ts_ms, event_type, img_path, mime_type, json_path, " +
                        "summary, actual_dir, signal_dir, is_win, mausam, rel_to_lock_ms, " +
                        "lock_epoch_ms, synced, tab_seconds, vis_speed_px, tape_scroll_norm, " +
                        "challenger_side, challenger_zone_id " +
                        "FROM forensics ORDER BY ts_ms DESC LIMIT ?",
                    arrayOf(safeLim.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        out.put(JSONObject().apply {
                            put("id", c.getLong(0))
                            put("roundId", c.getString(1) ?: "")
                            put("ts", c.getLong(2))
                            put("eventType", c.getString(3) ?: "")
                            put("imgPath", c.getString(4) ?: "")
                            put("mimeType", c.getString(5) ?: "")
                            put("jsonPath", c.getString(6) ?: "")
                            put("summary", c.getString(7) ?: "")
                            put("actualDir", c.getString(8) ?: "")
                            put("signalDir", c.getString(9) ?: "")
                            put("isWin", c.getInt(10))
                            put("mausam", c.getString(11) ?: "CLEAR")
                            put("relToLockMs", c.getLong(12))
                            put("lockEpochMs", c.getLong(13))
                            put("synced", c.getInt(14) == 1)
                            put("tabSeconds", c.getInt(15))
                            put("visSpeedPx", round2(c.getDouble(16)))
                            put("tapeScrollNorm", round2(c.getDouble(17)))
                            put("challengerSide", c.getString(18) ?: "NONE")
                            put("challengerZoneId", c.getString(19) ?: "")
                        })
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getRecentForensicsJson failed", t)
            }
        }
        return out
    }

    fun getLatestLossSnapshot(includeImageBase64: Boolean = false): JSONObject? {
        synchronized(dbLock) {
            val database = db ?: return null
            try {
                database.rawQuery(
                    "SELECT id, round_id, ts_ms, event_type, img_path, mime_type, json_path, " +
                        "summary, actual_dir, signal_dir, is_win, mausam, rel_to_lock_ms, " +
                        "lock_epoch_ms, synced, tab_seconds, vis_speed_px, tape_scroll_norm, " +
                        "challenger_side, challenger_zone_id " +
                        "FROM forensics WHERE event_type = 'LOSS' OR is_win = 0 ORDER BY ts_ms DESC LIMIT 1",
                    null
                ).use { c ->
                    if (!c.moveToFirst()) return null
                    val imgPath = c.getString(4) ?: ""
                    val mime = c.getString(5) ?: ""
                    val jsonPath = c.getString(6) ?: ""
                    return JSONObject().apply {
                        put("id", c.getLong(0))
                        put("roundId", c.getString(1) ?: "")
                        put("ts", c.getLong(2))
                        put("eventType", c.getString(3) ?: "")
                        put("imgPath", imgPath)
                        put("mimeType", mime)
                        put("jsonPath", jsonPath)
                        put("summary", c.getString(7) ?: "")
                        put("actualDir", c.getString(8) ?: "")
                        put("signalDir", c.getString(9) ?: "")
                        put("isWin", c.getInt(10))
                        put("mausam", c.getString(11) ?: "CLEAR")
                        put("relToLockMs", c.getLong(12))
                        put("lockEpochMs", c.getLong(13))
                        put("synced", c.getInt(14) == 1)
                        put("tabSeconds", c.getInt(15))
                        put("visSpeedPx", round2(c.getDouble(16)))
                        put("tapeScrollNorm", round2(c.getDouble(17)))
                        put("challengerSide", c.getString(18) ?: "NONE")
                        put("challengerZoneId", c.getString(19) ?: "")
                        if (includeImageBase64 && imgPath.isNotEmpty()) {
                            val f = File(imgPath)
                            if (f.exists() && f.isFile && f.length() <= 3_500_000L) {
                                put("imageBase64", Base64.encodeToString(f.readBytes(), Base64.NO_WRAP))
                            }
                        }
                        if (jsonPath.isNotEmpty()) {
                            val jf = File(jsonPath)
                            if (jf.exists() && jf.isFile && jf.length() <= 120_000L) {
                                put("sidecarText", jf.readText(Charsets.UTF_8))
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getLatestLossSnapshot failed", t)
                return null
            }
        }
    }

    fun setMeta(key: String, value: String) {
        val exec = executor ?: return
        exec.execute {
            synchronized(dbLock) {
                val database = db ?: return@execute
                try {
                    val cv = ContentValues().apply {
                        put("k", key)
                        put("v", value)
                    }
                    database.insertWithOnConflict("meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                } catch (t: Throwable) {
                    Log.w(TAG, "setMeta failed: $key", t)
                }
            }
        }
    }

    fun getRecentRoundsJson(limit: Int = 50): JSONArray {
        return queryRoundsInternal(mausamFilter = null, limit = limit)
    }

    fun getRoundsByMausamJson(mausam: String, limit: Int = 200): JSONArray {
        return queryRoundsInternal(mausamFilter = mausam.uppercase(), limit = limit)
    }

    private fun queryRoundsInternal(mausamFilter: String?, limit: Int): JSONArray {
        val out = JSONArray()
        val safeLim = limit.coerceIn(1, 1000)
        synchronized(dbLock) {
            val database = db ?: return out
            try {
                val sql = StringBuilder(
                    "SELECT round_id, start_ts, lock_ts, settle_ts, source, is_weekend, ist_hour, " +
                        "lock_px, predik_lock_px, settle_px, predik_settle_px, actual_dir, feed_valid, " +
                        "signal_dir, signal_score, signal_reason, formula_id, is_win, pool_up, pool_down, " +
                        "payout_mult, features_json, mult_up, mult_down, ev_up, ev_down, " +
                        "breakdown_json, snapshot_path, recent_outcomes, " +
                        "mausam, rel_to_lock_ms, synced, tab_seconds, vis_speed_px, vis_retrace, " +
                        "tape_scroll_norm, challenger_side, challenger_zone_id, challenger_relation " +
                        "FROM rounds "
                )
                val args = if (!mausamFilter.isNullOrBlank()) {
                    sql.append("WHERE mausam = ? ORDER BY lock_ts DESC LIMIT ?")
                    arrayOf(mausamFilter, safeLim.toString())
                } else {
                    sql.append("ORDER BY lock_ts DESC LIMIT ?")
                    arrayOf(safeLim.toString())
                }
                database.rawQuery(sql.toString(), args).use { c ->
                    while (c.moveToNext()) {
                        out.put(JSONObject().apply {
                            put("roundId", c.getString(0) ?: "")
                            put("startTs", c.getLong(1))
                            put("lockTs", c.getLong(2))
                            put("settleTs", c.getLong(3))
                            put("source", c.getString(4) ?: "")
                            put("isWeekend", c.getInt(5) == 1)
                            put("istHour", c.getInt(6))
                            put("lockPx", round2(c.getDouble(7)))
                            put("predikLockPx", round2(c.getDouble(8)))
                            put("settlePx", round2(c.getDouble(9)))
                            put("predikSettlePx", round2(c.getDouble(10)))
                            put("actualDir", c.getString(11) ?: "")
                            put("feedValid", c.getInt(12) == 1)
                            put("signalDir", c.getString(13) ?: "")
                            put("signalScore", round2(c.getDouble(14)))
                            put("signalReason", c.getString(15) ?: "")
                            put("formulaId", c.getString(16) ?: "")
                            put("isWin", c.getInt(17))
                            put("poolUp", round2(c.getDouble(18)))
                            put("poolDown", round2(c.getDouble(19)))
                            put("payoutMult", round2(c.getDouble(20)))
                            put("featuresJson", c.getString(21) ?: "{}")
                            put("multUp", round2(c.getDouble(22)))
                            put("multDown", round2(c.getDouble(23)))
                            put("evUp", round4(c.getDouble(24)))
                            put("evDown", round4(c.getDouble(25)))
                            put("breakdownJson", c.getString(26) ?: "{}")
                            put("snapshotPath", c.getString(27) ?: "")
                            put("recentOutcomes", c.getString(28) ?: "")
                            put("mausam", c.getString(29) ?: "CLEAR")
                            put("relToLockMs", c.getLong(30))
                            put("synced", c.getInt(31) == 1)
                            put("tabSeconds", c.getInt(32))
                            put("visSpeedPx", round2(c.getDouble(33)))
                            put("visRetrace", round4(c.getDouble(34)))
                            put("tapeScrollNorm", round2(c.getDouble(35)))
                            put("challengerSide", c.getString(36) ?: "NONE")
                            put("challengerZoneId", c.getString(37) ?: "")
                            put("challengerRelation", c.getString(38) ?: "")
                        })
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "queryRoundsInternal failed", t)
            }
        }
        return out
    }

    fun getChallengerHistoryJson(limit: Int = 200): JSONArray {
        val out = JSONArray()
        val safeLim = limit.coerceIn(1, 1000)
        synchronized(dbLock) {
            val database = db ?: return out
            try {
                database.rawQuery(
                    "SELECT id, round_id, ts_ms, lock_epoch_ms, rel_to_lock_ms, mausam, " +
                        "lab_side, main_side, actual_side, relation_to_main, zone_id, zone_stage, " +
                        "confidence_pct, similarity_pct, similar_count, blocked_leaks, " +
                        "is_verified_90, snapshot_path, reason " +
                        "FROM challenger_shadow ORDER BY ts_ms DESC LIMIT ?",
                    arrayOf(safeLim.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        out.put(JSONObject().apply {
                            put("id", c.getLong(0))
                            put("roundId", c.getString(1) ?: "")
                            put("tsMs", c.getLong(2))
                            put("lockEpochMs", c.getLong(3))
                            put("relToLockMs", c.getLong(4))
                            put("mausam", c.getString(5) ?: "CLEAR")
                            put("labSide", c.getString(6) ?: "NONE")
                            put("mainSide", c.getString(7) ?: "NONE")
                            put("actualSide", c.getString(8) ?: "NONE")
                            put("relationToMain", c.getString(9) ?: "")
                            put("zoneId", c.getString(10) ?: "")
                            put("zoneStage", c.getString(11) ?: "")
                            put("confidencePct", round2(c.getDouble(12)))
                            put("similarityPct", round2(c.getDouble(13)))
                            put("similarCount", c.getInt(14))
                            put("blockedLeaks", c.getInt(15))
                            put("isVerified90", c.getInt(16) == 1)
                            put("snapshotPath", c.getString(17) ?: "")
                            put("reason", c.getString(18) ?: "")
                        })
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getChallengerHistoryJson failed", t)
            }
        }
        return out
    }

    fun getRecentAnomaliesJson(limit: Int = 50): JSONArray {
        val out = JSONArray()
        val safeLim = limit.coerceIn(1, 300)
        synchronized(dbLock) {
            val database = db ?: return out
            try {
                database.rawQuery(
                    "SELECT id, ts_ms, settle_px, predik_px, anomaly_score, tag, summary, " +
                        "is_weekend, ist_hour, resolved_px_10s, resolved_move_10s, resolved " +
                        "FROM anomalies ORDER BY ts_ms DESC LIMIT ?",
                    arrayOf(safeLim.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        out.put(JSONObject().apply {
                            put("id", c.getLong(0))
                            put("ts", c.getLong(1))
                            put("px", round2(c.getDouble(2)))
                            put("predikPx", round2(c.getDouble(3)))
                            put("score", round2(c.getDouble(4)))
                            put("tag", c.getString(5) ?: "")
                            put("summary", c.getString(6) ?: "")
                            put("isWeekend", c.getInt(7) == 1)
                            put("istHour", c.getInt(8))
                            put("px10s", round2(c.getDouble(9)))
                            put("mv10s", round2(c.getDouble(10)))
                            put("resolved", c.getInt(11) == 1)
                        })
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getRecentAnomaliesJson failed", t)
            }
        }
        return out
    }

    fun getRecentSnapshotsJson(limit: Int = 60): JSONArray {
        val rows = ArrayList<JSONObject>()
        val safeLim = limit.coerceIn(1, 400)
        synchronized(dbLock) {
            val database = db ?: return JSONArray()
            try {
                database.rawQuery(
                    "SELECT raw_json FROM snapshots ORDER BY ts_ms DESC LIMIT ?",
                    arrayOf(safeLim.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val txt = c.getString(0) ?: continue
                        try {
                            rows.add(JSONObject(txt))
                        } catch (_: Throwable) {
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getRecentSnapshotsJson failed", t)
            }
        }
        val out = JSONArray()
        for (i in rows.size - 1 downTo 0) out.put(rows[i])
        return out
    }

    fun getStatsJson(): JSONObject {
        val snapTotal: Long
        val anomTotal: Long
        val roundTotal: Long
        val forensicTotal: Long
        val challengerTotal: Long
        synchronized(dbLock) {
            val database = db
            snapTotal = if (database != null) countTable(database, "snapshots") else 0L
            anomTotal = if (database != null) countTable(database, "anomalies") else 0L
            roundTotal = if (database != null) countTable(database, "rounds") else 0L
            forensicTotal = if (database != null) countTable(database, "forensics") else 0L
            challengerTotal = if (database != null) countTable(database, "challenger_shadow") else 0L
        }
        val bCount: Long
        val bMean: Double
        val bStd: Double
        val lMean: Double
        val pMean: Double
        synchronized(statsLock) {
            bCount = burstStats.count
            bMean = round2(burstStats.mean)
            bStd = round2(burstStats.std())
            lMean = round2(liqStats.mean)
            pMean = round2(pullStats.mean)
        }
        val obs = predikObs
        val storage = getStorageHealthJson()
        return JSONObject().apply {
            put("dbPath", getDbFilePath())
            put("snapshotsDir", getSnapshotsDir().absolutePath)
            put("dbSizeMb", storage.optDouble("dbSizeMb", 0.0))
            put("freeGb", storage.optDouble("freeGb", -1.0))
            put("lowSpaceWarning", storage.optBoolean("lowSpaceWarning", false))
            put("autoDeleteEnabled", autoDeleteEnabled)
            put("edge80Achieved", edge80Achieved)
            put("pruneStatus", lastPruneStatus)
            put("activeMausam", activeMausam)
            put("snapshotsDb", snapTotal)
            put("anomaliesDb", anomTotal)
            put("roundsDb", roundTotal)
            put("forensicsDb", forensicTotal)
            put("challengerShadowDb", challengerTotal)
            put("extraConn", lastExtraConn)
            put("writtenSession", writtenSnapshots.get())
            put("droppedSession", droppedSnapshots.get())
            put("anomaliesSession", anomalyCountSession.get())
            put("roundsSession", roundsLoggedSession.get())
            put("challengerSession", challengerLoggedSession.get())
            put("lastAnomalyTag", lastAnomalyTag)
            put("lastAnomalyScore", lastAnomalyScore)
            put("lastAnomalySummary", lastAnomalySummary)
            put("baselineSamples", bCount)
            put("burstMean", bMean)
            put("burstStd", bStd)
            put("liqMean", lMean)
            put("pullMean", pMean)
            put("predikFresh", obs.isFresh())
            put("predikSynced", obs.isFresh() && obs.synced)
            put("predikTabSeconds", obs.tabSeconds)
            put("predikPx", round2(obs.price))
            put("predikTargetPx", round2(obs.targetPrice))
            put("predikPhase", obs.phase)
            put("predikRemMs", obs.remainingMs)
            put("predikPoolUp", round2(obs.poolUp))
            put("predikPoolDown", round2(obs.poolDown))
            put("predikMultUp", round2(obs.multUp))
            put("predikMultDown", round2(obs.multDown))
            put("predikRecent", obs.recentOutcomes)
        }
    }

    // -------------------------------------------------------------------------
    // Database Schema & Safe Migrations
    // -------------------------------------------------------------------------

    private fun openDatabase() {
        val target = resolveWritableDbFile()
        synchronized(dbLock) {
            val database = SQLiteDatabase.openOrCreateDatabase(target, null)
            try {
                database.enableWriteAheadLogging()
            } catch (_: Throwable) {
                execPragma(database, "PRAGMA journal_mode=WAL")
            }
            execPragma(database, "PRAGMA busy_timeout=5000")
            execPragma(database, "PRAGMA synchronous=NORMAL")

            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS snapshots (
                    ts_ms INTEGER PRIMARY KEY,
                    settle_venue TEXT,
                    settle_px REAL,
                    predik_px REAL,
                    predik_gap REAL,
                    predik_phase TEXT,
                    predik_rem_ms INTEGER,
                    is_weekend INTEGER,
                    ist_hour INTEGER,
                    feed_valid INTEGER,
                    inv_reason TEXT,
                    max_lag_ms INTEGER,
                    cvd_total REAL,
                    d_cvd3 REAL,
                    d_cvd5 REAL,
                    d_cvd10 REAL,
                    d_cvd30 REAL,
                    bb500 REAL,
                    sb500 REAL,
                    bb1500 REAL,
                    sb1500 REAL,
                    bp1500 INTEGER,
                    sp1500 INTEGER,
                    big_b REAL,
                    big_s REAL,
                    pps REAL,
                    liq_l5 REAL,
                    liq_s5 REAL,
                    liq_n5 INTEGER,
                    pull_b REAL,
                    pull_a REAL,
                    mv1 REAL,
                    mv3 REAL,
                    mv5 REAL,
                    mv10 REAL,
                    eff3 REAL,
                    abs_flag TEXT,
                    fake_flag TEXT,
                    basis_sp REAL,
                    ll_sprd REAL,
                    ofi_z REAL,
                    obi20 REAL,
                    spread REAL,
                    micro_px REAL,
                    bid_wall_usd REAL,
                    ask_wall_usd REAL,
                    anomaly_score REAL,
                    anomaly_tag TEXT,
                    raw_json TEXT,
                    add_b REAL DEFAULT 0,
                    add_a REAL DEFAULT 0,
                    fill_b REAL DEFAULT 0,
                    fill_a REAL DEFAULT 0,
                    mult_up REAL DEFAULT 0,
                    mult_down REAL DEFAULT 0,
                    target_px REAL DEFAULT 0,
                    extra_conn INTEGER DEFAULT 0,
                    mausam TEXT DEFAULT 'CLEAR',
                    rel_to_lock_ms INTEGER DEFAULT 0,
                    tab_seconds INTEGER DEFAULT 10,
                    vis_speed_px REAL DEFAULT 0,
                    vis_retrace REAL DEFAULT 0,
                    tape_scroll_norm REAL DEFAULT 0,
                    bn_px REAL DEFAULT 0,
                    mv_1m REAL DEFAULT 0,
                    flips_5m INTEGER DEFAULT 0,
                    rng_15m REAL DEFAULT 0,
                    mv_24h REAL DEFAULT 0,
                    ord_rate REAL DEFAULT 1,
                    jump_flag INTEGER DEFAULT 0
                )
                """.trimIndent()
            )
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS anomalies (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts_ms INTEGER,
                    settle_px REAL,
                    predik_px REAL,
                    anomaly_score REAL,
                    tag TEXT,
                    summary TEXT,
                    is_weekend INTEGER,
                    ist_hour INTEGER,
                    resolved_px_10s REAL,
                    resolved_move_10s REAL,
                    resolved INTEGER DEFAULT 0
                )
                """.trimIndent()
            )
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS rounds (
                    round_id TEXT PRIMARY KEY,
                    start_ts INTEGER,
                    lock_ts INTEGER,
                    settle_ts INTEGER,
                    source TEXT,
                    is_weekend INTEGER,
                    ist_hour INTEGER,
                    lock_px REAL,
                    predik_lock_px REAL,
                    settle_px REAL,
                    predik_settle_px REAL,
                    actual_dir TEXT,
                    feed_valid INTEGER,
                    signal_dir TEXT,
                    signal_score REAL,
                    signal_reason TEXT,
                    formula_id TEXT,
                    is_win INTEGER,
                    pool_up REAL,
                    pool_down REAL,
                    payout_mult REAL,
                    features_json TEXT,
                    mult_up REAL DEFAULT 0,
                    mult_down REAL DEFAULT 0,
                    ev_up REAL DEFAULT 0,
                    ev_down REAL DEFAULT 0,
                    breakdown_json TEXT DEFAULT '{}',
                    snapshot_path TEXT DEFAULT '',
                    recent_outcomes TEXT DEFAULT '',
                    mausam TEXT DEFAULT 'CLEAR',
                    rel_to_lock_ms INTEGER DEFAULT -2000,
                    synced INTEGER DEFAULT 1,
                    tab_seconds INTEGER DEFAULT 10,
                    vis_speed_px REAL DEFAULT 0,
                    vis_retrace REAL DEFAULT 0,
                    tape_scroll_norm REAL DEFAULT 0,
                    challenger_side TEXT DEFAULT 'NONE',
                    challenger_zone_id TEXT DEFAULT '',
                    challenger_relation TEXT DEFAULT ''
                )
                """.trimIndent()
            )
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS forensics (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    round_id TEXT,
                    ts_ms INTEGER,
                    event_type TEXT,
                    img_path TEXT,
                    mime_type TEXT,
                    json_path TEXT,
                    summary TEXT,
                    actual_dir TEXT,
                    signal_dir TEXT,
                    is_win INTEGER,
                    mausam TEXT DEFAULT 'CLEAR',
                    rel_to_lock_ms INTEGER DEFAULT 0,
                    lock_epoch_ms INTEGER DEFAULT 0,
                    synced INTEGER DEFAULT 1,
                    tab_seconds INTEGER DEFAULT 10,
                    vis_speed_px REAL DEFAULT 0,
                    tape_scroll_norm REAL DEFAULT 0,
                    challenger_side TEXT DEFAULT 'NONE',
                    challenger_zone_id TEXT DEFAULT ''
                )
                """.trimIndent()
            )
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS challenger_shadow (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    round_id TEXT,
                    ts_ms INTEGER,
                    lock_epoch_ms INTEGER,
                    rel_to_lock_ms INTEGER,
                    mausam TEXT,
                    lab_side TEXT,
                    main_side TEXT,
                    actual_side TEXT,
                    relation_to_main TEXT,
                    zone_id TEXT,
                    zone_stage TEXT,
                    confidence_pct REAL,
                    similarity_pct REAL,
                    similar_count INTEGER,
                    blocked_leaks INTEGER,
                    is_verified_90 INTEGER DEFAULT 0,
                    snapshot_path TEXT DEFAULT '',
                    reason TEXT DEFAULT ''
                )
                """.trimIndent()
            )
            database.execSQL(
                """
                CREATE TABLE IF NOT EXISTS meta (
                    k TEXT PRIMARY KEY,
                    v TEXT
                )
                """.trimIndent()
            )

            // Safe upgrade migrations for existing predik_lab.db (zero data loss)
            ensureColumns(
                database,
                "snapshots",
                listOf(
                    "add_b" to "REAL DEFAULT 0",
                    "add_a" to "REAL DEFAULT 0",
                    "fill_b" to "REAL DEFAULT 0",
                    "fill_a" to "REAL DEFAULT 0",
                    "mult_up" to "REAL DEFAULT 0",
                    "mult_down" to "REAL DEFAULT 0",
                    "target_px" to "REAL DEFAULT 0",
                    "extra_conn" to "INTEGER DEFAULT 0",
                    "mausam" to "TEXT DEFAULT 'CLEAR'",
                    "rel_to_lock_ms" to "INTEGER DEFAULT 0",
                    "tab_seconds" to "INTEGER DEFAULT 10",
                    "vis_speed_px" to "REAL DEFAULT 0",
                    "vis_retrace" to "REAL DEFAULT 0",
                    "tape_scroll_norm" to "REAL DEFAULT 0",
                    "bn_px" to "REAL DEFAULT 0",
                    "mv_1m" to "REAL DEFAULT 0",
                    "flips_5m" to "INTEGER DEFAULT 0",
                    "rng_15m" to "REAL DEFAULT 0",
                    "mv_24h" to "REAL DEFAULT 0",
                    "ord_rate" to "REAL DEFAULT 1",
                    "jump_flag" to "INTEGER DEFAULT 0"
                )
            )
            ensureColumns(
                database,
                "rounds",
                listOf(
                    "mult_up" to "REAL DEFAULT 0",
                    "mult_down" to "REAL DEFAULT 0",
                    "ev_up" to "REAL DEFAULT 0",
                    "ev_down" to "REAL DEFAULT 0",
                    "breakdown_json" to "TEXT DEFAULT '{}'",
                    "snapshot_path" to "TEXT DEFAULT ''",
                    "recent_outcomes" to "TEXT DEFAULT ''",
                    "mausam" to "TEXT DEFAULT 'CLEAR'",
                    "rel_to_lock_ms" to "INTEGER DEFAULT -2000",
                    "synced" to "INTEGER DEFAULT 1",
                    "tab_seconds" to "INTEGER DEFAULT 10",
                    "vis_speed_px" to "REAL DEFAULT 0",
                    "vis_retrace" to "REAL DEFAULT 0",
                    "tape_scroll_norm" to "REAL DEFAULT 0",
                    "challenger_side" to "TEXT DEFAULT 'NONE'",
                    "challenger_zone_id" to "TEXT DEFAULT ''",
                    "challenger_relation" to "TEXT DEFAULT ''"
                )
            )
            ensureColumns(
                database,
                "forensics",
                listOf(
                    "mausam" to "TEXT DEFAULT 'CLEAR'",
                    "rel_to_lock_ms" to "INTEGER DEFAULT 0",
                    "lock_epoch_ms" to "INTEGER DEFAULT 0",
                    "synced" to "INTEGER DEFAULT 1",
                    "tab_seconds" to "INTEGER DEFAULT 10",
                    "vis_speed_px" to "REAL DEFAULT 0",
                    "tape_scroll_norm" to "REAL DEFAULT 0",
                    "challenger_side" to "TEXT DEFAULT 'NONE'",
                    "challenger_zone_id" to "TEXT DEFAULT ''"
                )
            )

            database.execSQL("CREATE INDEX IF NOT EXISTS idx_snap_ts ON snapshots(ts_ms)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_anom_ts ON anomalies(ts_ms)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_anom_res ON anomalies(resolved, ts_ms)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_round_ts ON rounds(lock_ts)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_round_mausam ON rounds(mausam, lock_ts)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_forensic_ts ON forensics(ts_ms)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_challenger_ts ON challenger_shadow(ts_ms)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_challenger_round ON challenger_shadow(round_id)")

            db = database
            dbFile = target
            Log.i(TAG, "Opened WAL database (v5.0 zero-auto-delete) at ${target.absolutePath}")
        }
    }

    private fun ensureColumns(database: SQLiteDatabase, table: String, cols: List<Pair<String, String>>) {
        val existing = HashSet<String>()
        try {
            database.rawQuery("PRAGMA table_info($table)", null).use { c ->
                val nameIdx = c.getColumnIndex("name")
                while (c.moveToNext()) {
                    if (nameIdx >= 0) existing.add(c.getString(nameIdx) ?: "")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "PRAGMA table_info failed: $table", t)
            return
        }
        for ((col, def) in cols) {
            if (!existing.contains(col)) {
                try {
                    database.execSQL("ALTER TABLE $table ADD COLUMN $col $def")
                } catch (t: Throwable) {
                    Log.w(TAG, "ALTER TABLE $table ADD $col failed", t)
                }
            }
        }
    }

    private fun resolveWritableSubDir(sub: String): File {
        val canTryExternal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
        if (canTryExternal) {
            try {
                val extDir = File(Environment.getExternalStorageDirectory(), "Documents/VAL_OS/$sub")
                if ((extDir.exists() || extDir.mkdirs()) && extDir.isDirectory) {
                    val probe = File(extDir, ".write_probe")
                    if (probe.createNewFile() || probe.exists()) {
                        probe.delete()
                        return extDir
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return File(context.filesDir, sub).apply { mkdirs() }
    }

    private fun resolveWritableDbFile(): File {
        val dir = resolveWritableSubDir("db")
        return File(dir, DB_FILE_NAME)
    }

    private fun pruneForensicFilesLocked(dir: File) {
        // Strict v5.0 Zero Auto-Delete lock until audited ~80% edge
        if (!autoDeleteEnabled) {
            lastPruneStatus = "ZERO_AUTO_DELETE_LOCK"
            return
        }
        try {
            val jsons = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
                ?.sortedByDescending { it.lastModified() } ?: return
            if (jsons.size <= MAX_FORENSIC_ITEMS) return
            for (i in MAX_FORENSIC_ITEMS until jsons.size) {
                val jf = jsons[i]
                val stem = jf.name.removeSuffix(".json")
                jf.delete()
                listOf("png", "jpg", "webp").forEach { ext ->
                    val img = File(dir, "$stem.$ext")
                    if (img.exists()) img.delete()
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun warmupBaseline() {
        val cutoff = System.currentTimeMillis() - BASELINE_WARMUP_MS
        synchronized(dbLock) {
            val database = db ?: return
            try {
                database.rawQuery(
                    "SELECT bb1500 + sb1500, liq_l5 + liq_s5, pull_b + pull_a, predik_gap " +
                        "FROM snapshots WHERE feed_valid = 1 AND ts_ms >= ? ORDER BY ts_ms DESC LIMIT 4000",
                    arrayOf(cutoff.toString())
                ).use { c ->
                    synchronized(statsLock) {
                        burstStats.reset()
                        liqStats.reset()
                        pullStats.reset()
                        gapStats.reset()
                        while (c.moveToNext()) {
                            burstStats.add(safeNum(c.getDouble(0)))
                            liqStats.add(safeNum(c.getDouble(1)))
                            pullStats.add(safeNum(c.getDouble(2)))
                            val g = abs(safeNum(c.getDouble(3)))
                            if (g > 0.0) gapStats.add(g)
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Baseline warmup skipped", t)
            }
        }
    }

    private fun flushAll() {
        val snapBatch = ArrayList<QueuedSnapshot>()
        val roundBatch = ArrayList<RoundRecord>()
        synchronized(queueLock) {
            while (snapshotQueue.isNotEmpty()) snapBatch.add(snapshotQueue.removeFirst())
            while (roundQueue.isNotEmpty()) roundBatch.add(roundQueue.removeFirst())
        }
        if (snapBatch.isEmpty() && roundBatch.isEmpty()) return

        synchronized(dbLock) {
            val database = db ?: return
            database.beginTransaction()
            try {
                var latestValidTs = 0L
                var latestValidPx = 0.0

                for (q in snapBatch) {
                    val s = q.snap
                    val e = q.event
                    val cv = ContentValues().apply {
                        put("ts_ms", s.tsMs)
                        put("settle_venue", s.settleVenue)
                        put("settle_px", safeNum(s.settlePrice))
                        put("predik_px", safeNum(e.predikPrice))
                        put("predik_gap", safeNum(e.predikGap))
                        put("predik_phase", e.predikPhase)
                        put("predik_rem_ms", e.predikRemMs)
                        put("is_weekend", if (e.isWeekend) 1 else 0)
                        put("ist_hour", e.istHour)
                        put("feed_valid", if (s.feedValid) 1 else 0)
                        put("inv_reason", s.invalidReason)
                        put("max_lag_ms", s.maxLagMs)
                        put("cvd_total", safeNum(s.cvdTotal))
                        put("d_cvd3", safeNum(s.cvdDelta3s))
                        put("d_cvd5", safeNum(s.cvdDelta5s))
                        put("d_cvd10", safeNum(s.cvdDelta10s))
                        put("d_cvd30", safeNum(s.cvdDelta30s))
                        put("bb500", safeNum(s.buyBurst500))
                        put("sb500", safeNum(s.sellBurst500))
                        put("bb1500", safeNum(s.buyBurst1500))
                        put("sb1500", safeNum(s.sellBurst1500))
                        put("bp1500", s.buyPrints1500)
                        put("sp1500", s.sellPrints1500)
                        put("big_b", safeNum(s.bigBuyUsd1500))
                        put("big_s", safeNum(s.bigSellUsd1500))
                        put("pps", safeNum(s.printsPerSec))
                        put("liq_l5", safeNum(s.liqLongUsd5s))
                        put("liq_s5", safeNum(s.liqShortUsd5s))
                        put("liq_n5", s.liqCount5s)
                        put("pull_b", safeNum(s.wallPulledBidUsd2s))
                        put("pull_a", safeNum(s.wallPulledAskUsd2s))
                        put("mv1", safeNum(s.priceMove1s))
                        put("mv3", safeNum(s.priceMove3s))
                        put("mv5", safeNum(s.priceMove5s))
                        put("mv10", safeNum(s.priceMove10s))
                        put("eff3", safeNum(s.pricePer100kCvd3s))
                        put("abs_flag", s.absorptionFlag)
                        put("fake_flag", s.fakeoutFlag)
                        put("basis_sp", safeNum(s.spotPerpBasis))
                        put("ll_sprd", safeNum(s.leadLagSpread))
                        put("ofi_z", safeNum(s.ofiZScore))
                        put("obi20", safeNum(s.primaryBook.obi20))
                        put("spread", safeNum(s.primaryBook.spread))
                        put("micro_px", safeNum(s.primaryBook.microPrice))
                        put("bid_wall_usd", safeNum(s.primaryBook.topBidWallUsd))
                        put("ask_wall_usd", safeNum(s.primaryBook.topAskWallUsd))
                        put("anomaly_score", safeNum(e.anomalyScore))
                        put("anomaly_tag", e.anomalyTag)
                        put("raw_json", q.rawJson)
                        put("add_b", safeNum(s.wallAddedBidUsd2s))
                        put("add_a", safeNum(s.wallAddedAskUsd2s))
                        put("fill_b", safeNum(s.wallFilledBidUsd2s))
                        put("fill_a", safeNum(s.wallFilledAskUsd2s))
                        put("mult_up", safeNum(q.multUp))
                        put("mult_down", safeNum(q.multDown))
                        put("target_px", safeNum(q.targetPrice))
                        put("extra_conn", s.extraVenuesConnected)
                        put("mausam", q.mausam)
                        put("rel_to_lock_ms", q.relToLockMs)
                        put("tab_seconds", q.tabSeconds)
                        put("vis_speed_px", safeNum(q.visSpeedPx))
                        put("vis_retrace", safeNum(q.visRetrace))
                        put("tape_scroll_norm", safeNum(q.tapeScrollNorm))
                        put("bn_px", safeNum(s.binancePrice))
                        put("mv_1m", safeNum(s.oneMinMoveUsd))
                        put("flips_5m", s.fiveMinFlips)
                        put("rng_15m", safeNum(s.fifteenMinRangeUsd))
                        put("mv_24h", safeNum(s.twentyFourHourMoveUsd))
                        put("ord_rate", safeNum(s.orderRateRatio))
                        put("jump_flag", if (s.feedJumpDetected) 1 else 0)
                    }
                    database.insertWithOnConflict("snapshots", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

                    if (q.triggerAnomaly) {
                        val av = ContentValues().apply {
                            put("ts_ms", s.tsMs)
                            put("settle_px", safeNum(s.settlePrice))
                            put("predik_px", safeNum(e.predikPrice))
                            put("anomaly_score", safeNum(e.anomalyScore))
                            put("tag", e.anomalyTag)
                            put("summary", e.anomalySummary)
                            put("is_weekend", if (e.isWeekend) 1 else 0)
                            put("ist_hour", e.istHour)
                            put("resolved", 0)
                        }
                        val rowId = database.insert("anomalies", null, av)
                        if (rowId > 0L) {
                            pendingAnomalies.addLast(PendingAnomaly(rowId, s.tsMs, s.settlePrice))
                        }
                    }

                    if (s.feedValid && s.settlePrice > 0.0) {
                        latestValidTs = s.tsMs
                        latestValidPx = s.settlePrice
                    }
                }

                if (latestValidTs > 0L && latestValidPx > 0.0) {
                    while (pendingAnomalies.isNotEmpty() &&
                        latestValidTs - pendingAnomalies.peekFirst()!!.tsMs >= ANOMALY_RESOLVE_MS
                    ) {
                        val p = pendingAnomalies.removeFirst()
                        val rv = ContentValues().apply {
                            put("resolved_px_10s", safeNum(latestValidPx))
                            put("resolved_move_10s", safeNum(latestValidPx - p.settlePx))
                            put("resolved", 1)
                        }
                        database.update("anomalies", rv, "id = ?", arrayOf(p.rowId.toString()))
                    }
                }

                for (r in roundBatch) {
                    val rv = ContentValues().apply {
                        put("round_id", r.roundId)
                        put("start_ts", r.startTs)
                        put("lock_ts", r.lockTs)
                        put("settle_ts", r.settleTs)
                        put("source", r.source)
                        put("is_weekend", if (r.isWeekend) 1 else 0)
                        put("ist_hour", r.istHour)
                        put("lock_px", safeNum(r.lockPx))
                        put("predik_lock_px", safeNum(r.predikLockPx))
                        put("settle_px", safeNum(r.settlePx))
                        put("predik_settle_px", safeNum(r.predikSettlePx))
                        put("actual_dir", r.actualDir)
                        put("feed_valid", if (r.feedValid) 1 else 0)
                        put("signal_dir", r.signalDir)
                        put("signal_score", safeNum(r.signalScore))
                        put("signal_reason", r.signalReason)
                        put("formula_id", r.formulaId)
                        put("is_win", r.isWin)
                        put("pool_up", safeNum(r.poolUp))
                        put("pool_down", safeNum(r.poolDown))
                        put("payout_mult", safeNum(r.payoutMult))
                        put("features_json", r.featuresJson)
                        put("mult_up", safeNum(r.multUp))
                        put("mult_down", safeNum(r.multDown))
                        put("ev_up", safeNum(r.evUp))
                        put("ev_down", safeNum(r.evDown))
                        put("breakdown_json", r.breakdownJson)
                        put("snapshot_path", r.snapshotPath)
                        put("recent_outcomes", r.recentOutcomes)
                        put("mausam", r.mausam.ifBlank { activeMausam }.uppercase())
                        put("rel_to_lock_ms", r.relToLockMs)
                        put("synced", if (r.synced) 1 else 0)
                        put("tab_seconds", r.tabSeconds)
                        put("vis_speed_px", safeNum(r.visualSpeedPx))
                        put("vis_retrace", safeNum(r.visualRetrace))
                        put("tape_scroll_norm", safeNum(r.tapeScrollNorm))
                        put("challenger_side", r.challengerSide)
                        put("challenger_zone_id", r.challengerZoneId)
                        put("challenger_relation", r.challengerRelation)
                    }
                    database.insertWithOnConflict("rounds", null, rv, SQLiteDatabase.CONFLICT_REPLACE)
                }

                database.setTransactionSuccessful()
                writtenSnapshots.addAndGet(snapBatch.size.toLong())
            } finally {
                database.endTransaction()
            }
        }
    }

    private fun pruneOldRows() {
        // Strict v5.0 Zero Auto-Delete lock until audited ~80% edge
        if (!autoDeleteEnabled) {
            lastPruneStatus = "ZERO_AUTO_DELETE_LOCK"
            return
        }
        val now = System.currentTimeMillis()
        synchronized(dbLock) {
            val database = db ?: return
            database.beginTransaction()
            try {
                database.delete(
                    "snapshots",
                    "ts_ms < ?",
                    arrayOf((now - SNAPSHOT_RETENTION_MS).toString())
                )
                database.delete(
                    "anomalies",
                    "ts_ms < ?",
                    arrayOf((now - LONG_RETENTION_MS).toString())
                )
                database.delete(
                    "rounds",
                    "lock_ts < ?",
                    arrayOf((now - LONG_RETENTION_MS).toString())
                )
                database.delete(
                    "forensics",
                    "ts_ms < ?",
                    arrayOf((now - LONG_RETENTION_MS).toString())
                )
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        }
        pruneForensicFilesLocked(getSnapshotsDir())
    }

    private fun execPragma(database: SQLiteDatabase, sql: String) {
        try {
            database.rawQuery(sql, null).use { it.moveToFirst() }
        } catch (t: Throwable) {
            Log.w(TAG, "PRAGMA skipped: $sql", t)
        }
    }

    private fun countTable(database: SQLiteDatabase, table: String): Long {
        return try {
            database.rawQuery("SELECT COUNT(*) FROM $table", null).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
        } catch (_: Throwable) {
            0L
        }
    }

    private fun getDatabaseSizeMb(): Double {
        val f = dbFile ?: return 0.0
        var bytes = f.length()
        val wal = File(f.absolutePath + "-wal")
        val shm = File(f.absolutePath + "-shm")
        if (wal.exists()) bytes += wal.length()
        if (shm.exists()) bytes += shm.length()
        return bytes / (1024.0 * 1024.0)
    }

    private fun minScoreBonus(x: Double, cap: Double): Double =
        when {
            x <= 0.0 -> 0.0
            x >= cap -> cap
            else -> x
        }
}
