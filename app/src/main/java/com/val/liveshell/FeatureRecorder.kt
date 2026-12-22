package com.`val`.liveshell

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Environment
import android.os.SystemClock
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
 * VAL OS — predik-lab persistent microstructure recorder (SQLite WAL).
 * Stores 250ms snapshots in batched transactions, tracks rolling baseline
 * Z-scores (up to 10h warmup) to mark unusual moves/anomalies, auto-resolves
 * 10s post-anomaly price outcomes, and logs paper rounds for walk-forward review.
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
        val updatedElapsedMs: Long = 0L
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
        val featuresJson: String
    )

    private data class QueuedSnapshot(
        val snap: MultiExchangeFeed.MarketSnapshot,
        val event: RecorderEvent,
        val rawJson: String,
        val triggerAnomaly: Boolean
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
                // Slow exponential drift once window reaches ~10h (4/sec * 36000)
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
        private const val SNAPSHOT_RETENTION_MS = 48L * 60L * 60L * 1000L
        private const val LONG_RETENTION_MS = 14L * 24L * 60L * 60L * 1000L
        private const val BASELINE_WARMUP_MS = 10L * 60L * 60L * 1000L
        private val IST_TZ: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")

        private fun safeNum(v: Double): Double = if (v.isFinite()) v else 0.0
        private fun round2(v: Double): Double = if (v.isFinite()) round(v * 100.0) / 100.0 else 0.0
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

    @Volatile private var predikObs: PredikObs = PredikObs()
    @Volatile private var lastAnomalyElapsedMs: Long = 0L
    @Volatile private var lastAnomalyTag: String = "NONE"
    @Volatile private var lastAnomalySummary: String = ""
    @Volatile private var lastAnomalyScore: Double = 0.0

    private val writtenSnapshots = AtomicLong(0L)
    private val droppedSnapshots = AtomicLong(0L)
    private val anomalyCountSession = AtomicLong(0L)
    private val roundsLoggedSession = AtomicLong(0L)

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
                Log.e(TAG, "DB prune failed", t)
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

    fun updatePredikObservation(
        price: Double,
        phase: String,
        remainingMs: Long,
        poolUp: Double,
        poolDown: Double,
        roundId: String
    ) {
        val cleanPx = if (price.isFinite() && price > 0.0) price else 0.0
        val cleanUp = if (poolUp.isFinite() && poolUp >= 0.0) poolUp else 0.0
        val cleanDn = if (poolDown.isFinite() && poolDown >= 0.0) poolDown else 0.0
        predikObs = PredikObs(
            price = cleanPx,
            phase = phase.ifBlank { "UNKNOWN" }.uppercase(),
            remainingMs = remainingMs,
            poolUp = cleanUp,
            poolDown = cleanDn,
            roundId = roundId,
            updatedWallMs = System.currentTimeMillis(),
            updatedElapsedMs = SystemClock.elapsedRealtime()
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
        val predikGap = if (obsFresh && snap.settlePrice > 0.0) {
            safeNum(obs.price - snap.settlePrice)
        } else 0.0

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
        }

        val tagStr = if (tags.isEmpty()) "NONE" else tags.joinToString(",")
        val summary = if (tags.isEmpty()) {
            ""
        } else {
            "px=${round2(snap.settlePrice)} dCvd3=${snap.cvdDelta3s.toLong()} " +
                "bb1.5=${snap.buyBurst1500.toLong()} sb1.5=${snap.sellBurst1500.toLong()} " +
                "liq5=${liqTotal.toLong()} pull2=${pullTotal.toLong()} " +
                "ofiZ=${round2(snap.ofiZScore)} gap=${round2(predikGap)}"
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
            snapshotQueue.addLast(QueuedSnapshot(snap, ev, rawJson, shouldInsertAnomaly))
        }

        return ev
    }

    fun enqueueRound(record: RoundRecord) {
        synchronized(queueLock) {
            roundQueue.addLast(record)
        }
        roundsLoggedSession.incrementAndGet()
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
        val out = JSONArray()
        val safeLim = limit.coerceIn(1, 500)
        synchronized(dbLock) {
            val database = db ?: return out
            try {
                database.rawQuery(
                    "SELECT round_id, start_ts, lock_ts, settle_ts, source, is_weekend, ist_hour, " +
                        "lock_px, predik_lock_px, settle_px, predik_settle_px, actual_dir, feed_valid, " +
                        "signal_dir, signal_score, signal_reason, formula_id, is_win, pool_up, pool_down, " +
                        "payout_mult, features_json FROM rounds ORDER BY lock_ts DESC LIMIT ?",
                    arrayOf(safeLim.toString())
                ).use { c ->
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
                        })
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getRecentRoundsJson failed", t)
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
        synchronized(dbLock) {
            val database = db
            snapTotal = if (database != null) countTable(database, "snapshots") else 0L
            anomTotal = if (database != null) countTable(database, "anomalies") else 0L
            roundTotal = if (database != null) countTable(database, "rounds") else 0L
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
        return JSONObject().apply {
            put("dbPath", getDbFilePath())
            put("dbSizeMb", round2(getDatabaseSizeMb()))
            put("snapshotsDb", snapTotal)
            put("anomaliesDb", anomTotal)
            put("roundsDb", roundTotal)
            put("writtenSession", writtenSnapshots.get())
            put("droppedSession", droppedSnapshots.get())
            put("anomaliesSession", anomalyCountSession.get())
            put("roundsSession", roundsLoggedSession.get())
            put("lastAnomalyTag", lastAnomalyTag)
            put("lastAnomalyScore", lastAnomalyScore)
            put("lastAnomalySummary", lastAnomalySummary)
            put("baselineSamples", bCount)
            put("burstMean", bMean)
            put("burstStd", bStd)
            put("liqMean", lMean)
            put("pullMean", pMean)
            put("predikFresh", obs.isFresh())
            put("predikPx", round2(obs.price))
            put("predikPhase", obs.phase)
            put("predikRemMs", obs.remainingMs)
            put("predikPoolUp", round2(obs.poolUp))
            put("predikPoolDown", round2(obs.poolDown))
        }
    }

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
                    raw_json TEXT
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
                    features_json TEXT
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
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_snap_ts ON snapshots(ts_ms)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_anom_ts ON anomalies(ts_ms)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_anom_res ON anomalies(resolved, ts_ms)")
            database.execSQL("CREATE INDEX IF NOT EXISTS idx_round_ts ON rounds(lock_ts)")

            db = database
            dbFile = target
            Log.i(TAG, "Opened WAL database at ${target.absolutePath}")
        }
    }

    private fun resolveWritableDbFile(): File {
        val canTryExternal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
        if (canTryExternal) {
            try {
                val extDir = File(Environment.getExternalStorageDirectory(), "Documents/VAL_OS/db")
                if ((extDir.exists() || extDir.mkdirs()) && extDir.isDirectory) {
                    val probe = File(extDir, ".write_probe")
                    if (probe.createNewFile() || probe.exists()) {
                        probe.delete()
                        return File(extDir, DB_FILE_NAME)
                    }
                }
            } catch (_: Throwable) {
            }
        }
        val internal = context.getDatabasePath(DB_FILE_NAME)
        internal.parentFile?.mkdirs()
        return internal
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
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        }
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
