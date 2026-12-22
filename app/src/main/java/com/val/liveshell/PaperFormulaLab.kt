package com.`val`.liveshell

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.ArrayDeque
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * VAL OS — predik-lab Two-Brain Paper Engine.
 * 1) Offline fast Kotlin evaluator (0-5ms): scores every 20s BID -> 10s LOCK round
 *    against active formula.json + shadow candidate formulas (walk-forward testing).
 * 2) Text-only Gemini researcher: reviews recent resolved rounds + anomalies every
 *    N rounds and queues strictly validated candidate formulas for unseen-round testing.
 *
 * Strict paper-observation mode only (zero live order execution).
 */
class PaperFormulaLab(
    private val context: Context,
    private val recorder: FeatureRecorder
) {
    data class FormulaSpec(
        val id: String = "base_v1",
        val notes: String = "Initial balanced microstructure formula",
        val wCvd3: Double = 1.2,
        val wCvd5: Double = 0.8,
        val wCvd10: Double = 0.4,
        val wBurst500: Double = 1.0,
        val wBurst1500: Double = 1.1,
        val wBigTrade: Double = 0.8,
        val wObi20: Double = 0.9,
        val wVenueObi: Double = 0.7,
        val wOfiZ: Double = 0.9,
        val wBasis: Double = 0.35,
        val wWallPull: Double = 1.0,
        val wLiq: Double = 0.65,
        val wAbsorption: Double = 1.35,
        val wFakeout: Double = 1.5,
        val wCandle1s: Double = 0.45,
        val wPredikGap: Double = 0.9,
        val cvdScaleUsd: Double = 180_000.0,
        val burstScaleUsd: Double = 120_000.0,
        val bigTradeScaleUsd: Double = 100_000.0,
        val wallPullScaleUsd: Double = 200_000.0,
        val liqScaleUsd: Double = 120_000.0,
        val basisScaleUsd: Double = 25.0,
        val gapScaleUsd: Double = 10.0,
        val minScore: Double = 1.8,
        val weekendMinScoreBoost: Double = 0.35,
        val maxSpreadUsd: Double = 8.0,
        val minPrintsPerSec: Double = 2.0,
        val maxAllowedLagMs: Long = 450L,
        val payoutMult: Double = 1.85,
        val flatEpsilonUsd: Double = 0.01,
        val clockOffsetSec: Int = 0,
        val lockDurationMs: Long = 10_000L,
        val autoPromote: Boolean = false,
        val minEvalRounds: Int = 30,
        val minEdgeMargin: Double = 0.03,
        val reviewEveryRounds: Int = 40
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("notes", notes)
            put("wCvd3", round4(wCvd3))
            put("wCvd5", round4(wCvd5))
            put("wCvd10", round4(wCvd10))
            put("wBurst500", round4(wBurst500))
            put("wBurst1500", round4(wBurst1500))
            put("wBigTrade", round4(wBigTrade))
            put("wObi20", round4(wObi20))
            put("wVenueObi", round4(wVenueObi))
            put("wOfiZ", round4(wOfiZ))
            put("wBasis", round4(wBasis))
            put("wWallPull", round4(wWallPull))
            put("wLiq", round4(wLiq))
            put("wAbsorption", round4(wAbsorption))
            put("wFakeout", round4(wFakeout))
            put("wCandle1s", round4(wCandle1s))
            put("wPredikGap", round4(wPredikGap))
            put("cvdScaleUsd", round2(cvdScaleUsd))
            put("burstScaleUsd", round2(burstScaleUsd))
            put("bigTradeScaleUsd", round2(bigTradeScaleUsd))
            put("wallPullScaleUsd", round2(wallPullScaleUsd))
            put("liqScaleUsd", round2(liqScaleUsd))
            put("basisScaleUsd", round2(basisScaleUsd))
            put("gapScaleUsd", round2(gapScaleUsd))
            put("minScore", round4(minScore))
            put("weekendMinScoreBoost", round4(weekendMinScoreBoost))
            put("maxSpreadUsd", round2(maxSpreadUsd))
            put("minPrintsPerSec", round2(minPrintsPerSec))
            put("maxAllowedLagMs", maxAllowedLagMs)
            put("payoutMult", round4(payoutMult))
            put("flatEpsilonUsd", round4(flatEpsilonUsd))
            put("clockOffsetSec", clockOffsetSec)
            put("lockDurationMs", lockDurationMs)
            put("autoPromote", autoPromote)
            put("minEvalRounds", minEvalRounds)
            put("minEdgeMargin", round4(minEdgeMargin))
            put("reviewEveryRounds", reviewEveryRounds)
        }
    }

    private data class EvalResult(
        val direction: String, // "UP", "DOWN", "SKIP"
        val score: Double,
        val reason: String,
        val featuresJson: String
    )

    private class BucketStats(
        var wins: Int = 0,
        var losses: Int = 0,
        var skips: Int = 0,
        var netUnits: Double = 0.0
    ) {
        val resolved: Int get() = wins + losses
        val winRate: Double get() = if (resolved > 0) wins.toDouble() / resolved.toDouble() else 0.0

        fun record(isWin: Int, payoutMult: Double) {
            when (isWin) {
                1 -> {
                    wins++
                    netUnits += max(0.01, payoutMult - 1.0)
                }
                0 -> {
                    losses++
                    netUnits -= 1.0
                }
                else -> skips++
            }
        }

        fun reset() {
            wins = 0
            losses = 0
            skips = 0
            netUnits = 0.0
        }

        fun toJson(): JSONObject = JSONObject().apply {
            put("wins", wins)
            put("losses", losses)
            put("skips", skips)
            put("resolved", resolved)
            put("wrPct", round2(winRate * 100.0))
            put("netUnits", round2(netUnits))
        }
    }

    private class CandidateState(
        val spec: FormulaSpec,
        val source: String,
        val createdTs: Long,
        val overall: BucketStats = BucketStats(),
        val weekday: BucketStats = BucketStats(),
        val weekend: BucketStats = BucketStats(),
        var pendingRoundId: String = "",
        var pendingDir: String = "SKIP",
        var pendingScore: Double = 0.0,
        var pendingReason: String = "",
        var status: String = "TESTING"
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", spec.id)
            put("source", source)
            put("createdTs", createdTs)
            put("status", status)
            put("overall", overall.toJson())
            put("weekday", weekday.toJson())
            put("weekend", weekend.toJson())
            put("spec", spec.toJson())
        }
    }

    private data class PendingRound(
        val roundId: String,
        val startTs: Long,
        val lockTs: Long,
        val source: String,
        val isWeekend: Boolean,
        val istHour: Int,
        val lockPx: Double,
        val predikLockPx: Double,
        val feedValidAtLock: Boolean,
        val signalDir: String,
        val signalScore: Double,
        val signalReason: String,
        val formulaId: String,
        val poolUp: Double,
        val poolDown: Double,
        val payoutMult: Double,
        val featuresJson: String
    )

    companion object {
        private const val TAG = "PaperFormulaLab"
        private const val PREFS_NAME = "val_predik_lab_secure"
        private const val PREF_KEY_ENC = "gemini_api_key_enc"
        private const val PREF_MODEL = "gemini_model"
        private const val KEYSTORE_ALIAS = "val_predik_gemini_key_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_MODEL = "gemini-2.5-flash"

        private const val FILE_FORMULA = "formula.json"
        private const val FILE_CANDIDATES = "formula_candidates.json"
        private const val FILE_REVIEWS = "gemini_reviews.jsonl"

        private const val MAX_CANDIDATES = 5
        private const val MAX_REVIEW_HISTORY = 12
        private const val MIN_LOCK_GAP_MS = 15_000L
        private const val AUTO_REVIEW_COOLDOWN_MS = 5L * 60_000L
        private const val MANUAL_REVIEW_COOLDOWN_MS = 15_000L

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val IST_TZ: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")

        private fun round2(v: Double): Double = if (v.isFinite()) round(v * 100.0) / 100.0 else 0.0
        private fun round4(v: Double): Double = if (v.isFinite()) round(v * 10_000.0) / 10_000.0 else 0.0
        private fun clamp(v: Double, lo: Double, hi: Double): Double =
            if (!v.isFinite()) 0.0 else min(hi, max(lo, v))

        private fun optFiniteDouble(
            obj: JSONObject,
            key: String,
            fallback: Double,
            lo: Double,
            hi: Double
        ): Double {
            if (!obj.has(key) || obj.isNull(key)) return fallback
            val raw = obj.optDouble(key, Double.NaN)
            return if (raw.isFinite()) raw.coerceIn(lo, hi) else fallback
        }

        private fun optClampedInt(
            obj: JSONObject,
            key: String,
            fallback: Int,
            lo: Int,
            hi: Int
        ): Int {
            if (!obj.has(key) || obj.isNull(key)) return fallback
            val raw = obj.optDouble(key, Double.NaN)
            return if (raw.isFinite()) raw.toInt().coerceIn(lo, hi) else fallback
        }
    }

    private val started = AtomicBoolean(false)
    private val reviewInFlight = AtomicBoolean(false)
    private val stateLock = Any()

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var ioExecutor: ScheduledExecutorService? = null

    @Volatile private var sessionApiKeyFallback: String = ""
    @Volatile private var activeFormula: FormulaSpec = FormulaSpec()
    @Volatile private var lastPredikPhase: String = "UNKNOWN"
    @Volatile private var lastLockWallMs: Long = 0L
    @Volatile private var lastSyntheticCycleLocked: Long = Long.MIN_VALUE
    @Volatile private var lastReviewElapsedMs: Long = 0L
    @Volatile private var lastReviewStatus: String = "IDLE"
    @Volatile private var lastReviewSummary: String = ""
    @Volatile private var lastReviewError: String = ""
    @Volatile private var lastRoundEventSummary: String = "WAITING"

    // Protected by `stateLock`
    private var pendingRound: PendingRound? = null
    private val candidates = ArrayList<CandidateState>()
    private val activeOverall = BucketStats()
    private val activeWeekday = BucketStats()
    private val activeWeekend = BucketStats()
    private val reviewHistory = ArrayDeque<JSONObject>()
    private var roundsSinceReview: Int = 0
    private var totalRoundsSettled: Int = 0
    private var candidateSeq: Int = 0
    private var lastSignalDir: String = "WAIT"
    private var lastSignalScore: Double = 0.0
    private var lastSignalReason: String = ""
    private var currentRoundPhase: String = "BID"

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "VAL-FormulaLab").apply { isDaemon = true }
        }
        ioExecutor = exec
        exec.execute {
            try {
                ensureModuleFilesAndLoad()
            } catch (t: Throwable) {
                Log.e(TAG, "Lab init failed", t)
            }
        }
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        ioExecutor?.shutdownNow()
        ioExecutor = null
    }

    fun setGeminiConfig(apiKey: String, model: String? = null): JSONObject {
        val cleanKey = apiKey.trim()
        val cleanModel = model?.trim().orEmpty()
        var persisted = false
        if (cleanKey.isNotEmpty()) {
            val enc = encryptSecret(cleanKey)
            if (enc != null) {
                prefs.edit().putString(PREF_KEY_ENC, enc).apply()
                sessionApiKeyFallback = ""
                persisted = true
            } else {
                sessionApiKeyFallback = cleanKey
            }
        }
        if (cleanModel.isNotEmpty() && cleanModel.length <= 80 && !cleanModel.contains("/") && !cleanModel.contains("?")) {
            prefs.edit().putString(PREF_MODEL, cleanModel).apply()
        }
        return JSONObject().apply {
            put("ok", true)
            put("hasKey", readGeminiApiKey().isNotEmpty())
            put("persistedEncrypted", persisted)
            put("model", getGeminiModel())
        }
    }

    fun clearGeminiKey() {
        prefs.edit().remove(PREF_KEY_ENC).apply()
        sessionApiKeyFallback = ""
    }

    fun getGeminiModel(): String =
        prefs.getString(PREF_MODEL, DEFAULT_MODEL)?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL

    fun getActiveFormulaJson(): String = activeFormula.toJson().toString(2)

    fun reloadFormulaFromDisk(): JSONObject {
        return try {
            val f = File(resolveModulesDir(), FILE_FORMULA)
            if (!f.exists()) {
                writeTextSafe(f, activeFormula.toJson().toString(2))
                return JSONObject().put("ok", true).put("id", activeFormula.id).put("source", "default_created")
            }
            applyFormulaJson(f.readText(Charsets.UTF_8))
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "reload_failed")
        }
    }

    fun applyFormulaJson(rawJson: String): JSONObject {
        return try {
            val obj = JSONObject(rawJson)
            val parsed = parseFormulaJson(obj, activeFormula)
            synchronized(stateLock) {
                activeFormula = parsed
                activeOverall.reset()
                activeWeekday.reset()
                activeWeekend.reset()
                roundsSinceReview = 0
            }
            val f = File(resolveModulesDir(), FILE_FORMULA)
            writeTextSafe(f, parsed.toJson().toString(2))
            recorder.setMeta("active_formula_id", parsed.id)
            JSONObject().put("ok", true).put("id", parsed.id).put("formula", parsed.toJson())
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "invalid_formula_json")
        }
    }

    fun promoteCandidate(formulaId: String): JSONObject {
        val target: FormulaSpec
        synchronized(stateLock) {
            val idx = candidates.indexOfFirst { it.spec.id == formulaId }
            if (idx < 0) return JSONObject().put("ok", false).put("error", "candidate_not_found")
            target = candidates.removeAt(idx).spec
            activeFormula = target
            activeOverall.reset()
            activeWeekday.reset()
            activeWeekend.reset()
            roundsSinceReview = 0
        }
        persistFormulaAndCandidatesAsync()
        recorder.setMeta("active_formula_id", target.id)
        return JSONObject().put("ok", true).put("promotedId", target.id)
    }

    fun onSnapshot(
        snap: MultiExchangeFeed.MarketSnapshot,
        ev: FeatureRecorder.RecorderEvent
    ): JSONObject? {
        val nowWall = snap.tsMs
        val nowElapsed = SystemClock.elapsedRealtime()
        val obs = recorder.getPredikObservation()
        val obsFresh = obs.isFresh(nowElapsed)
        val formula = activeFormula

        var roundEvent: JSONObject? = null
        var shouldTriggerReview = false

        // 1) Settle pending round once lockDurationMs passes or Predik exits LOCK phase
        val pendingSnap: PendingRound? = synchronized(stateLock) { pendingRound }
        if (pendingSnap != null) {
            val elapsedSinceLock = nowWall - pendingSnap.lockTs
            val predikExitedLock = obsFresh &&
                pendingSnap.source == "PREDIK_DOM" &&
                obs.phase == "BID" &&
                elapsedSinceLock >= 5_000L
            val timerDone = elapsedSinceLock >= formula.lockDurationMs

            if (predikExitedLock || timerDone) {
                val settleRes = settleRound(pendingSnap, snap, obs, obsFresh, formula, nowWall)
                roundEvent = settleRes.first
                shouldTriggerReview = settleRes.second
            }
        }

        // 2) Detect new LOCK entry (only when no round is currently pending)
        val curPendingExists = synchronized(stateLock) { pendingRound != null }
        val domPhase = if (obsFresh) obs.phase else "UNKNOWN"
        val prevPhase = lastPredikPhase
        lastPredikPhase = domPhase

        val cycleSpanMs = 30_000L
        val offsetMs = formula.clockOffsetSec * 1000L
        val shifted = nowWall - offsetMs
        val cycleIdx = Math.floorDiv(shifted, cycleSpanMs)
        val secInCycle = ((shifted - cycleIdx * cycleSpanMs) / 1000L).toInt()
        val syntheticPhase = if (secInCycle < 20) "BID" else "LOCK"

        val activePhaseLabel = if (obsFresh && domPhase != "UNKNOWN") domPhase else syntheticPhase
        synchronized(stateLock) { currentRoundPhase = activePhaseLabel }

        if (!curPendingExists && (nowWall - lastLockWallMs) >= MIN_LOCK_GAP_MS) {
            val domTriggered = obsFresh && prevPhase == "BID" && domPhase == "LOCK"
            val synTriggered = (!obsFresh || domPhase == "UNKNOWN") &&
                secInCycle in 20..24 &&
                cycleIdx != lastSyntheticCycleLocked

            if (domTriggered || synTriggered) {
                val source = if (domTriggered) "PREDIK_DOM" else "SYNTHETIC_30S"
                val roundId = if (domTriggered && obs.roundId.isNotBlank()) {
                    obs.roundId
                } else if (domTriggered) {
                    "pd_${nowWall / 1000L}"
                } else {
                    "syn_$cycleIdx"
                }
                if (synTriggered) lastSyntheticCycleLocked = cycleIdx
                lastLockWallMs = nowWall
                roundEvent = lockNewRound(roundId, source, snap, ev, obs, obsFresh, formula, nowWall)
            }
        }

        // 3) Auto-trigger text-only Gemini researcher in background
        if (shouldTriggerReview) {
            triggerGeminiReviewAsync(manual = false)
        }

        return roundEvent
    }

    private fun lockNewRound(
        roundId: String,
        source: String,
        snap: MultiExchangeFeed.MarketSnapshot,
        ev: FeatureRecorder.RecorderEvent,
        obs: FeatureRecorder.PredikObs,
        obsFresh: Boolean,
        formula: FormulaSpec,
        nowWall: Long
    ): JSONObject {
        val activeEval = evaluateFormula(snap, ev, formula)
        val payout = computeEffectivePayout(obs, obsFresh, formula)
        val p = PendingRound(
            roundId = roundId,
            startTs = nowWall - 20_000L,
            lockTs = nowWall,
            source = source,
            isWeekend = ev.isWeekend,
            istHour = ev.istHour,
            lockPx = snap.settlePrice,
            predikLockPx = if (obsFresh) obs.price else 0.0,
            feedValidAtLock = snap.feedValid && snap.settlePrice > 0.0,
            signalDir = activeEval.direction,
            signalScore = activeEval.score,
            signalReason = activeEval.reason,
            formulaId = formula.id,
            poolUp = if (obsFresh) obs.poolUp else 0.0,
            poolDown = if (obsFresh) obs.poolDown else 0.0,
            payoutMult = payout,
            featuresJson = activeEval.featuresJson
        )

        synchronized(stateLock) {
            pendingRound = p
            lastSignalDir = activeEval.direction
            lastSignalScore = activeEval.score
            lastSignalReason = activeEval.reason
            lastRoundEventSummary = "LOCK $source ${activeEval.direction} (${round2(activeEval.score)})"
            for (c in candidates) {
                val ce = evaluateFormula(snap, ev, c.spec)
                c.pendingRoundId = roundId
                c.pendingDir = ce.direction
                c.pendingScore = ce.score
                c.pendingReason = ce.reason
            }
        }

        return JSONObject().apply {
            put("type", "LOCK")
            put("roundId", roundId)
            put("source", source)
            put("dir", activeEval.direction)
            put("score", round2(activeEval.score))
            put("reason", activeEval.reason)
            put("lockPx", round2(snap.settlePrice))
            put("predikLockPx", round2(p.predikLockPx))
            put("payout", round2(payout))
            put("formulaId", formula.id)
        }
    }

    private fun settleRound(
        p: PendingRound,
        snap: MultiExchangeFeed.MarketSnapshot,
        obs: FeatureRecorder.PredikObs,
        obsFresh: Boolean,
        formula: FormulaSpec,
        nowWall: Long
    ): Pair<JSONObject, Boolean> {
        val predikSettlePx = if (obsFresh) obs.price else 0.0
        val usePredikPair = p.predikLockPx > 0.0 && predikSettlePx > 0.0
        val useExchangePair = !usePredikPair && p.feedValidAtLock && snap.feedValid && p.lockPx > 0.0 && snap.settlePrice > 0.0

        val actualDir = when {
            usePredikPair -> {
                val diff = predikSettlePx - p.predikLockPx
                when {
                    diff > formula.flatEpsilonUsd -> "UP"
                    diff < -formula.flatEpsilonUsd -> "DOWN"
                    else -> "FLAT"
                }
            }
            useExchangePair -> {
                val diff = snap.settlePrice - p.lockPx
                when {
                    diff > formula.flatEpsilonUsd -> "UP"
                    diff < -formula.flatEpsilonUsd -> "DOWN"
                    else -> "FLAT"
                }
            }
            else -> "VOID"
        }

        val activeWin = scoreDirection(p.signalDir, actualDir)
        val record = FeatureRecorder.RoundRecord(
            roundId = p.roundId,
            startTs = p.startTs,
            lockTs = p.lockTs,
            settleTs = nowWall,
            source = p.source,
            isWeekend = p.isWeekend,
            istHour = p.istHour,
            lockPx = p.lockPx,
            predikLockPx = p.predikLockPx,
            settlePx = snap.settlePrice,
            predikSettlePx = predikSettlePx,
            actualDir = actualDir,
            feedValid = p.feedValidAtLock && (usePredikPair || snap.feedValid),
            signalDir = p.signalDir,
            signalScore = p.signalScore,
            signalReason = p.signalReason,
            formulaId = p.formulaId,
            isWin = activeWin,
            poolUp = p.poolUp,
            poolDown = p.poolDown,
            payoutMult = p.payoutMult,
            featuresJson = p.featuresJson
        )
        recorder.enqueueRound(record)

        var promotedId: String? = null
        var shouldReview = false
        var dirtyCandidates = false

        synchronized(stateLock) {
            pendingRound = null
            totalRoundsSettled++

            if (actualDir != "VOID") {
                activeOverall.record(activeWin, p.payoutMult)
                if (p.isWeekend) activeWeekend.record(activeWin, p.payoutMult)
                else activeWeekday.record(activeWin, p.payoutMult)
                roundsSinceReview++
            }

            val breakEven = if (p.payoutMult > 1.0) 1.0 / p.payoutMult else 0.55
            var bestPromoteIdx = -1
            var bestPromoteWr = breakEven + formula.minEdgeMargin

            for (i in candidates.indices) {
                val c = candidates[i]
                if (c.pendingRoundId != p.roundId) continue
                val cWin = scoreDirection(c.pendingDir, actualDir)
                if (actualDir != "VOID") {
                    c.overall.record(cWin, p.payoutMult)
                    if (p.isWeekend) c.weekend.record(cWin, p.payoutMult)
                    else c.weekday.record(cWin, p.payoutMult)
                    dirtyCandidates = true

                    if (c.overall.resolved >= formula.minEvalRounds) {
                        val wr = c.overall.winRate
                        val beatsActive = activeOverall.resolved < 10 || wr > activeOverall.winRate + 0.01
                        if (wr >= breakEven + formula.minEdgeMargin && beatsActive) {
                            c.status = "READY_TO_PROMOTE"
                            if (wr > bestPromoteWr) {
                                bestPromoteWr = wr
                                bestPromoteIdx = i
                            }
                        } else if (wr < breakEven - 0.04) {
                            c.status = "UNDERPERFORMING"
                        } else {
                            c.status = "TESTING"
                        }
                    }
                }
                c.pendingRoundId = ""
                c.pendingDir = "SKIP"
            }

            if (formula.autoPromote && bestPromoteIdx >= 0) {
                val chosen = candidates.removeAt(bestPromoteIdx)
                activeFormula = chosen.spec
                activeOverall.reset()
                activeWeekday.reset()
                activeWeekend.reset()
                roundsSinceReview = 0
                promotedId = chosen.spec.id
                dirtyCandidates = true
            }

            val statusLabel = when (activeWin) {
                1 -> "WIN"
                0 -> "LOSS"
                else -> if (actualDir == "VOID") "VOID" else "SKIP"
            }
            lastRoundEventSummary = "SETTLE $actualDir | $statusLabel (${p.signalDir})"

            if (roundsSinceReview >= formula.reviewEveryRounds && readGeminiApiKey().isNotEmpty()) {
                val nowElapsed = SystemClock.elapsedRealtime()
                if (!reviewInFlight.get() && (nowElapsed - lastReviewElapsedMs) >= AUTO_REVIEW_COOLDOWN_MS) {
                    shouldReview = true
                    roundsSinceReview = 0
                }
            }
        }

        if (promotedId != null) {
            recorder.setMeta("active_formula_id", promotedId!!)
        }
        if (dirtyCandidates || promotedId != null) {
            persistFormulaAndCandidatesAsync()
        }

        val evt = JSONObject().apply {
            put("type", "SETTLE")
            put("roundId", p.roundId)
            put("actualDir", actualDir)
            put("signalDir", p.signalDir)
            put("isWin", activeWin)
            put("lockPx", round2(p.lockPx))
            put("settlePx", round2(snap.settlePrice))
            put("predikLockPx", round2(p.predikLockPx))
            put("predikSettlePx", round2(predikSettlePx))
            if (promotedId != null) put("promotedId", promotedId)
        }
        return Pair(evt, shouldReview)
    }

    private fun scoreDirection(signalDir: String, actualDir: String): Int {
        if (signalDir != "UP" && signalDir != "DOWN") return -1
        if (actualDir != "UP" && actualDir != "DOWN") return -1
        return if (signalDir == actualDir) 1 else 0
    }

    private fun computeEffectivePayout(
        obs: FeatureRecorder.PredikObs,
        obsFresh: Boolean,
        formula: FormulaSpec
    ): Double {
        if (obsFresh && obs.poolUp > 0.0 && obs.poolDown > 0.0) {
            // Keep payout conservative inside realistic bounds
            return formula.payoutMult.coerceIn(1.1, 3.0)
        }
        return formula.payoutMult.coerceIn(1.1, 3.0)
    }

    private fun evaluateFormula(
        snap: MultiExchangeFeed.MarketSnapshot,
        ev: FeatureRecorder.RecorderEvent,
        f: FormulaSpec
    ): EvalResult {
        val compactFeatures = JSONObject().apply {
            put("dCvd3", snap.cvdDelta3s.toLong())
            put("dCvd5", snap.cvdDelta5s.toLong())
            put("dCvd10", snap.cvdDelta10s.toLong())
            put("bb500", snap.buyBurst500.toLong())
            put("sb500", snap.sellBurst500.toLong())
            put("bb1500", snap.buyBurst1500.toLong())
            put("sb1500", snap.sellBurst1500.toLong())
            put("bigB", snap.bigBuyUsd1500.toLong())
            put("bigS", snap.bigSellUsd1500.toLong())
            put("obi20", round4(snap.primaryBook.obi20))
            put("ofiZ", round4(snap.ofiZScore))
            put("pullB", snap.wallPulledBidUsd2s.toLong())
            put("pullA", snap.wallPulledAskUsd2s.toLong())
            put("liqL", snap.liqLongUsd5s.toLong())
            put("liqS", snap.liqShortUsd5s.toLong())
            put("abs", snap.absorptionFlag)
            put("fake", snap.fakeoutFlag)
            put("basis", round2(snap.spotPerpBasis))
            put("pGap", round2(ev.predikGap))
            put("pps", round2(snap.printsPerSec))
            put("sprd", round2(snap.primaryBook.spread))
            put("anom", ev.anomalyTag)
        }.toString()

        // Hard safety / data quality gates
        if (!snap.feedValid || snap.settlePrice <= 0.0) {
            return EvalResult("SKIP", 0.0, "INVALID_FEED:${snap.invalidReason}", compactFeatures)
        }
        if (snap.maxLagMs > f.maxAllowedLagMs) {
            return EvalResult("SKIP", 0.0, "LAG_${snap.maxLagMs}ms", compactFeatures)
        }
        if (f.maxSpreadUsd > 0.0 && snap.primaryBook.spread > f.maxSpreadUsd) {
            return EvalResult("SKIP", 0.0, "WIDE_SPREAD_${round2(snap.primaryBook.spread)}", compactFeatures)
        }
        if (snap.printsPerSec < f.minPrintsPerSec) {
            return EvalResult("SKIP", 0.0, "LOW_TAPE_${round2(snap.printsPerSec)}", compactFeatures)
        }

        val cvdScale = max(10_000.0, f.cvdScaleUsd)
        val burstScale = max(10_000.0, f.burstScaleUsd)
        val bigScale = max(10_000.0, f.bigTradeScaleUsd)
        val pullScale = max(10_000.0, f.wallPullScaleUsd)
        val liqScale = max(10_000.0, f.liqScaleUsd)
        val basisScale = max(1.0, f.basisScaleUsd)
        val gapScale = max(1.0, f.gapScaleUsd)

        val sCvd3 = clamp(snap.cvdDelta3s / cvdScale, -3.0, 3.0) * f.wCvd3
        val sCvd5 = clamp(snap.cvdDelta5s / (cvdScale * 1.4), -3.0, 3.0) * f.wCvd5
        val sCvd10 = clamp(snap.cvdDelta10s / (cvdScale * 2.0), -3.0, 3.0) * f.wCvd10
        val sBurst500 = clamp((snap.buyBurst500 - snap.sellBurst500) / (burstScale * 0.6), -3.0, 3.0) * f.wBurst500
        val sBurst1500 = clamp((snap.buyBurst1500 - snap.sellBurst1500) / burstScale, -3.0, 3.0) * f.wBurst1500
        val sBig = clamp((snap.bigBuyUsd1500 - snap.bigSellUsd1500) / bigScale, -3.0, 3.0) * f.wBigTrade
        val sObi = clamp(snap.primaryBook.obi20, -1.0, 1.0) * f.wObi20

        var vObiSum = 0.0
        var vObiN = 0
        snap.venueObi.values.forEach { v ->
            if (v.isFinite()) {
                vObiSum += v
                vObiN++
            }
        }
        val avgVObi = if (vObiN > 0) vObiSum / vObiN else 0.0
        val sVenueObi = clamp(avgVObi, -1.0, 1.0) * f.wVenueObi
        val sOfiZ = clamp(snap.ofiZScore, -3.5, 3.5) * f.wOfiZ * 0.5
        val sBasis = clamp(snap.spotPerpBasis / basisScale, -2.0, 2.0) * f.wBasis

        // Bid wall pulled -> downward pressure; Ask wall pulled -> upward pressure
        val sPull = clamp((snap.wallPulledAskUsd2s - snap.wallPulledBidUsd2s) / pullScale, -2.5, 2.5) * f.wWallPull
        // Short liqs (forced buys) -> upward; Long liqs (forced sells) -> downward
        val sLiq = clamp((snap.liqShortUsd5s - snap.liqLongUsd5s) / liqScale, -2.5, 2.5) * f.wLiq

        // Polarity matches MultiExchangeFeed.kt:
        // BULL_ABSORB = strong buying CVD without upward price move -> passive ask wall absorbing buyers (bearish trap)
        // BEAR_ABSORB = strong selling CVD without downward price move -> passive bid wall absorbing sellers (bullish trap)
        val sAbs = when (snap.absorptionFlag) {
            "BULL_ABSORB" -> -1.0 * f.wAbsorption
            "BEAR_ABSORB" -> 1.0 * f.wAbsorption
            else -> 0.0
        }

        val sFake = when (snap.fakeoutFlag) {
            "FAKE_UP_INTO_SELL" -> -1.0 * f.wFakeout
            "FAKE_DOWN_INTO_BUY" -> 1.0 * f.wFakeout
            else -> 0.0
        }

        val c = snap.prevCandle ?: snap.activeCandle
        val sCandle = if (c != null) {
            val dir = if (c.close >= c.open) 1.0 else -1.0
            val wickBias = (c.lowerWick - c.upperWick) / max(0.5, c.range)
            clamp(dir * c.bodyRatio * 0.7 + wickBias * 0.6, -1.5, 1.5) * f.wCandle1s
        } else 0.0

        // Predik gap = predikPx - settlePx; negative gap means exchange already moved UP ahead of Predik
        val sGap = if (ev.predikPrice > 0.0) {
            clamp(-ev.predikGap / gapScale, -2.0, 2.0) * f.wPredikGap
        } else 0.0

        val total = sCvd3 + sCvd5 + sCvd10 + sBurst500 + sBurst1500 + sBig +
            sObi + sVenueObi + sOfiZ + sBasis + sPull + sLiq + sAbs + sFake + sCandle + sGap

        val minReq = f.minScore + if (ev.isWeekend) f.weekendMinScoreBoost else 0.0
        val direction = when {
            total >= minReq -> "UP"
            total <= -minReq -> "DOWN"
            else -> "SKIP"
        }

        val reasons = ArrayList<String>(4)
        if (snap.fakeoutFlag != "NONE") reasons.add(snap.fakeoutFlag)
        if (snap.absorptionFlag != "NONE") reasons.add(snap.absorptionFlag)
        if (abs(sBurst1500) >= 0.4) reasons.add(if (sBurst1500 > 0) "BURST_B" else "BURST_S")
        if (abs(sCvd3) >= 0.4) reasons.add(if (sCvd3 > 0) "CVD3+" else "CVD3-")
        if (abs(sPull) >= 0.4) reasons.add(if (sPull > 0) "PULL_A" else "PULL_B")
        if (abs(sGap) >= 0.35) reasons.add(if (sGap > 0) "LAG_UP" else "LAG_DN")
        val reasonStr = if (reasons.isEmpty()) "WEAK_EDGE" else reasons.joinToString("+")

        return EvalResult(direction, round4(total), reasonStr, compactFeatures)
    }

    fun triggerGeminiReviewAsync(manual: Boolean): JSONObject {
        val apiKey = readGeminiApiKey()
        if (apiKey.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "GEMINI_KEY_MISSING")
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        val cooldown = if (manual) MANUAL_REVIEW_COOLDOWN_MS else AUTO_REVIEW_COOLDOWN_MS
        if ((nowElapsed - lastReviewElapsedMs) < cooldown) {
            return JSONObject().put("ok", false).put("error", "REVIEW_COOLDOWN")
        }
        if (!reviewInFlight.compareAndSet(false, true)) {
            return JSONObject().put("ok", false).put("error", "REVIEW_ALREADY_RUNNING")
        }
        lastReviewElapsedMs = nowElapsed
        lastReviewStatus = "RUNNING"
        lastReviewError = ""

        val exec = ioExecutor
        if (exec == null) {
            reviewInFlight.set(false)
            lastReviewStatus = "STOPPED"
            return JSONObject().put("ok", false).put("error", "LAB_STOPPED")
        }

        exec.execute {
            try {
                runGeminiReviewBlocking(apiKey)
            } catch (t: Throwable) {
                lastReviewStatus = "ERROR"
                lastReviewError = t.message?.take(120) ?: "review_failed"
                Log.e(TAG, "Gemini review error", t)
            } finally {
                reviewInFlight.set(false)
            }
        }
        return JSONObject().put("ok", true).put("status", "RUNNING")
    }

    private fun runGeminiReviewBlocking(apiKey: String) {
        val model = getGeminiModel()
        val rounds = recorder.getRecentRoundsJson(45)
        if (rounds.length() < 8) {
            lastReviewStatus = "NEED_MORE_ROUNDS"
            lastReviewSummary = "Need at least 8 settled rounds (have ${rounds.length()})."
            return
        }
        val anomalies = recorder.getRecentAnomaliesJson(18)

        val prompt = buildResearchPrompt(rounds, anomalies)
        val reqBodyObj = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", prompt))
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.25)
                put("maxOutputTokens", 1200)
                put("responseMimeType", "application/json")
            })
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(reqBodyObj.toString().toRequestBody(JSON_MEDIA))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val bodyText = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                lastReviewStatus = "HTTP_${resp.code}"
                lastReviewError = bodyText.take(180)
                return
            }

            val root = JSONObject(bodyText)
            val parts = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
            val sb = StringBuilder()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    sb.append(parts.optJSONObject(i)?.optString("text").orEmpty())
                }
            }
            val cleaned = stripCodeFences(sb.toString()).trim()
            val resultJson = JSONObject(cleaned)

            val analysis = resultJson.optString("analysis").take(600)
            val patterns = resultJson.optJSONArray("patternsFound") ?: JSONArray()
            val candObj = resultJson.optJSONObject("candidateFormula")

            var addedCandId = ""
            if (candObj != null) {
                val seq: Int
                synchronized(stateLock) {
                    candidateSeq++
                    seq = candidateSeq
                }
                val baseSpec = activeFormula
                val parsedCand = parseFormulaJson(candObj, baseSpec).let { spec ->
                    val safeId = spec.id.replace(Regex("[^a-zA-Z0-9_-]"), "").take(24)
                    val finalId = if (safeId.isNotBlank() && safeId != baseSpec.id) safeId else "gem_r$seq"
                    spec.copy(id = finalId)
                }

                synchronized(stateLock) {
                    if (candidates.none { it.spec.id == parsedCand.id }) {
                        if (candidates.size >= MAX_CANDIDATES) {
                            val dropIdx = candidates.indexOfFirst { it.status == "UNDERPERFORMING" }
                                .takeIf { it >= 0 } ?: 0
                            candidates.removeAt(dropIdx)
                        }
                        candidates.add(CandidateState(parsedCand, "GEMINI", System.currentTimeMillis()))
                        addedCandId = parsedCand.id
                    }
                }
                if (addedCandId.isNotEmpty()) persistFormulaAndCandidatesSync()
            }

            val reviewLog = JSONObject().apply {
                put("ts", System.currentTimeMillis())
                put("model", model)
                put("roundsReviewed", rounds.length())
                put("addedCandidate", addedCandId)
                put("analysis", analysis)
                put("patterns", patterns)
            }
            synchronized(stateLock) {
                reviewHistory.addFirst(reviewLog)
                while (reviewHistory.size > MAX_REVIEW_HISTORY) reviewHistory.removeLast()
            }
            appendReviewJsonl(reviewLog.toString())

            lastReviewStatus = "OK"
            lastReviewSummary = if (addedCandId.isNotEmpty()) {
                "Added $addedCandId | ${analysis.take(180)}"
            } else {
                analysis.take(220)
            }
            recorder.setMeta("last_gemini_review_ts", System.currentTimeMillis().toString())
        }
    }

    private fun buildResearchPrompt(rounds: JSONArray, anomalies: JSONArray): String {
        val status = getStatusJson()
        val cal = Calendar.getInstance(IST_TZ)
        val dayType = if (cal.get(Calendar.DAY_OF_WEEK) in listOf(Calendar.SATURDAY, Calendar.SUNDAY)) {
            "WEEKEND"
        } else "WEEKDAY"

        return """
You are a quantitative microstructure researcher analyzing paper rounds for a 20s BID -> 10s LOCK BTC binary prediction game (observation only, no real-money execution).

Current session context:
- DayType: $dayType
- Break-even win rate at payoutMult=${activeFormula.payoutMult}: ${round2((1.0 / max(1.01, activeFormula.payoutMult)) * 100.0)}%
- Active formula JSON: ${activeFormula.toJson()}
- Active stats: ${status.optJSONObject("activeStats")}

Field definitions (STRICT polarity):
- BULL_ABSORB: positive dCvd5 (aggressive buying) but price stayed flat/down -> buyers absorbed at ask wall (bearish trap, negative weight moves signal DOWN).
- BEAR_ABSORB: negative dCvd5 (aggressive selling) but price stayed flat/up -> sellers absorbed at bid wall (bullish trap, positive weight moves signal UP).
- FAKE_UP_INTO_SELL: upward 3s pop into heavy 1.5s sell burst (bearish).
- FAKE_DOWN_INTO_BUY: downward 3s drop into heavy 1.5s buy burst (bullish).
- pullB / pullA: bid / ask spoof wall pulled USD in last 2s.
- liqL / liqS: long / short liquidation USD in last 5s.
- pGap: predikPx - settlePx (negative means exchange moved UP ahead of Predik).
- isWin: 1=win, 0=loss, -1=skip/flat/void.

Recent resolved rounds JSON (most recent first):
$rounds

Recent resolved anomalies JSON (mv10s = price move 10s after anomaly):
$anomalies

Task:
1) Identify concrete loss causes (e.g. weekend noise, fakeouts, low prints, wrong weight polarity, premature skip threshold).
2) Suggest ONE refined candidate formula to test walk-forward on unseen rounds. Avoid extreme weights; tune modestly toward higher precision rather than over-trading.

Respond ONLY with valid JSON matching this schema:
{
  "analysis": "short concrete Hinglish/English summary under 450 chars",
  "patternsFound": ["pattern 1", "pattern 2"],
  "candidateFormula": {
    "id": "gem_short_name",
    "notes": "why this change helps",
    "wCvd3": number (-4..4),
    "wCvd5": number (-4..4),
    "wCvd10": number (-4..4),
    "wBurst500": number (-4..4),
    "wBurst1500": number (-4..4),
    "wBigTrade": number (-4..4),
    "wObi20": number (-4..4),
    "wVenueObi": number (-4..4),
    "wOfiZ": number (-4..4),
    "wBasis": number (-4..4),
    "wWallPull": number (-4..4),
    "wLiq": number (-4..4),
    "wAbsorption": number (-4..4),
    "wFakeout": number (-4..4),
    "wCandle1s": number (-4..4),
    "wPredikGap": number (-4..4),
    "minScore": number (0.5..6.0),
    "weekendMinScoreBoost": number (0..3.0),
    "maxSpreadUsd": number (1..30),
    "minPrintsPerSec": number (0.5..25)
  }
}
        """.trimIndent()
    }

    fun getStatusJson(): JSONObject {
        val f = activeFormula
        val candArr = JSONArray()
        val revArr = JSONArray()
        val activeStatsObj: JSONObject
        val phase: String
        val sigDir: String
        val sigScore: Double
        val sigReason: String
        val settled: Int
        val rSince: Int
        val hasPending: Boolean

        synchronized(stateLock) {
            phase = currentRoundPhase
            sigDir = lastSignalDir
            sigScore = lastSignalScore
            sigReason = lastSignalReason
            settled = totalRoundsSettled
            rSince = roundsSinceReview
            hasPending = pendingRound != null
            activeStatsObj = JSONObject().apply {
                put("overall", activeOverall.toJson())
                put("weekday", activeWeekday.toJson())
                put("weekend", activeWeekend.toJson())
            }
            candidates.forEach { candArr.put(it.toJson()) }
            reviewHistory.forEach { revArr.put(it) }
        }

        val breakEvenPct = round2((1.0 / max(1.01, f.payoutMult)) * 100.0)
        return JSONObject().apply {
            put("phase", phase)
            put("hasPendingRound", hasPending)
            put("lastRoundEvent", lastRoundEventSummary)
            put("lastSignalDir", sigDir)
            put("lastSignalScore", round2(sigScore))
            put("lastSignalReason", sigReason)
            put("totalSettled", settled)
            put("roundsSinceReview", rSince)
            put("reviewEveryRounds", f.reviewEveryRounds)
            put("breakEvenPct", breakEvenPct)
            put("activeFormula", f.toJson())
            put("activeStats", activeStatsObj)
            put("candidates", candArr)
            put("hasGeminiKey", readGeminiApiKey().isNotEmpty())
            put("geminiModel", getGeminiModel())
            put("reviewInFlight", reviewInFlight.get())
            put("lastReviewStatus", lastReviewStatus)
            put("lastReviewSummary", lastReviewSummary)
            put("lastReviewError", lastReviewError)
            put("recentReviews", revArr)
            put("moduleDir", resolveModulesDir().absolutePath)
        }
    }

    private fun parseFormulaJson(obj: JSONObject, base: FormulaSpec): FormulaSpec {
        val rawId = obj.optString("id", base.id).trim()
        val cleanId = if (rawId.isNotEmpty()) rawId.take(32) else base.id
        return base.copy(
            id = cleanId,
            notes = obj.optString("notes", base.notes).take(220),
            wCvd3 = optFiniteDouble(obj, "wCvd3", base.wCvd3, -4.0, 4.0),
            wCvd5 = optFiniteDouble(obj, "wCvd5", base.wCvd5, -4.0, 4.0),
            wCvd10 = optFiniteDouble(obj, "wCvd10", base.wCvd10, -4.0, 4.0),
            wBurst500 = optFiniteDouble(obj, "wBurst500", base.wBurst500, -4.0, 4.0),
            wBurst1500 = optFiniteDouble(obj, "wBurst1500", base.wBurst1500, -4.0, 4.0),
            wBigTrade = optFiniteDouble(obj, "wBigTrade", base.wBigTrade, -4.0, 4.0),
            wObi20 = optFiniteDouble(obj, "wObi20", base.wObi20, -4.0, 4.0),
            wVenueObi = optFiniteDouble(obj, "wVenueObi", base.wVenueObi, -4.0, 4.0),
            wOfiZ = optFiniteDouble(obj, "wOfiZ", base.wOfiZ, -4.0, 4.0),
            wBasis = optFiniteDouble(obj, "wBasis", base.wBasis, -4.0, 4.0),
            wWallPull = optFiniteDouble(obj, "wWallPull", base.wWallPull, -4.0, 4.0),
            wLiq = optFiniteDouble(obj, "wLiq", base.wLiq, -4.0, 4.0),
            wAbsorption = optFiniteDouble(obj, "wAbsorption", base.wAbsorption, -4.0, 4.0),
            wFakeout = optFiniteDouble(obj, "wFakeout", base.wFakeout, -4.0, 4.0),
            wCandle1s = optFiniteDouble(obj, "wCandle1s", base.wCandle1s, -4.0, 4.0),
            wPredikGap = optFiniteDouble(obj, "wPredikGap", base.wPredikGap, -4.0, 4.0),
            cvdScaleUsd = optFiniteDouble(obj, "cvdScaleUsd", base.cvdScaleUsd, 10_000.0, 5_000_000.0),
            burstScaleUsd = optFiniteDouble(obj, "burstScaleUsd", base.burstScaleUsd, 10_000.0, 5_000_000.0),
            bigTradeScaleUsd = optFiniteDouble(obj, "bigTradeScaleUsd", base.bigTradeScaleUsd, 10_000.0, 2_000_000.0),
            wallPullScaleUsd = optFiniteDouble(obj, "wallPullScaleUsd", base.wallPullScaleUsd, 10_000.0, 5_000_000.0),
            liqScaleUsd = optFiniteDouble(obj, "liqScaleUsd", base.liqScaleUsd, 10_000.0, 5_000_000.0),
            basisScaleUsd = optFiniteDouble(obj, "basisScaleUsd", base.basisScaleUsd, 1.0, 500.0),
            gapScaleUsd = optFiniteDouble(obj, "gapScaleUsd", base.gapScaleUsd, 1.0, 200.0),
            minScore = optFiniteDouble(obj, "minScore", base.minScore, 0.3, 8.0),
            weekendMinScoreBoost = optFiniteDouble(obj, "weekendMinScoreBoost", base.weekendMinScoreBoost, 0.0, 4.0),
            maxSpreadUsd = optFiniteDouble(obj, "maxSpreadUsd", base.maxSpreadUsd, 0.5, 50.0),
            minPrintsPerSec = optFiniteDouble(obj, "minPrintsPerSec", base.minPrintsPerSec, 0.0, 50.0),
            maxAllowedLagMs = optClampedInt(obj, "maxAllowedLagMs", base.maxAllowedLagMs.toInt(), 100, 3_000).toLong(),
            payoutMult = optFiniteDouble(obj, "payoutMult", base.payoutMult, 1.1, 3.0),
            flatEpsilonUsd = optFiniteDouble(obj, "flatEpsilonUsd", base.flatEpsilonUsd, 0.0, 5.0),
            clockOffsetSec = optClampedInt(obj, "clockOffsetSec", base.clockOffsetSec, -29, 29),
            lockDurationMs = optClampedInt(obj, "lockDurationMs", base.lockDurationMs.toInt(), 3_000, 60_000).toLong(),
            autoPromote = obj.optBoolean("autoPromote", base.autoPromote),
            minEvalRounds = optClampedInt(obj, "minEvalRounds", base.minEvalRounds, 10, 500),
            minEdgeMargin = optFiniteDouble(obj, "minEdgeMargin", base.minEdgeMargin, 0.0, 0.25),
            reviewEveryRounds = optClampedInt(obj, "reviewEveryRounds", base.reviewEveryRounds, 10, 200)
        )
    }

    private fun resolveModulesDir(): File {
        val canTryExternal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
        if (canTryExternal) {
            try {
                val extDir = File(Environment.getExternalStorageDirectory(), "Documents/VAL_OS/val_modules")
                if ((extDir.exists() || extDir.mkdirs()) && extDir.isDirectory) {
                    val probe = File(extDir, ".lab_probe")
                    if (probe.createNewFile() || probe.exists()) {
                        probe.delete()
                        return extDir
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return File(context.filesDir, "val_modules").apply { mkdirs() }
    }

    private fun ensureModuleFilesAndLoad() {
        val dir = resolveModulesDir()
        val formulaFile = File(dir, FILE_FORMULA)
        if (formulaFile.exists()) {
            try {
                val parsed = parseFormulaJson(JSONObject(formulaFile.readText(Charsets.UTF_8)), FormulaSpec())
                synchronized(stateLock) { activeFormula = parsed }
            } catch (t: Throwable) {
                Log.w(TAG, "Invalid formula.json, keeping defaults", t)
            }
        } else {
            writeTextSafe(formulaFile, activeFormula.toJson().toString(2))
        }

        val candFile = File(dir, FILE_CANDIDATES)
        if (candFile.exists()) {
            try {
                val arr = JSONArray(candFile.readText(Charsets.UTF_8))
                val loaded = ArrayList<CandidateState>()
                for (i in 0 until min(arr.length(), MAX_CANDIDATES)) {
                    val item = arr.optJSONObject(i) ?: continue
                    val specObj = item.optJSONObject("spec") ?: continue
                    val spec = parseFormulaJson(specObj, activeFormula)
                    val overall = readBucket(item.optJSONObject("overall"))
                    val weekday = readBucket(item.optJSONObject("weekday"))
                    val weekend = readBucket(item.optJSONObject("weekend"))
                    loaded.add(
                        CandidateState(
                            spec = spec,
                            source = item.optString("source", "SAVED"),
                            createdTs = item.optLong("createdTs", System.currentTimeMillis()),
                            overall = overall,
                            weekday = weekday,
                            weekend = weekend,
                            status = item.optString("status", "TESTING")
                        )
                    )
                }
                synchronized(stateLock) {
                    candidates.clear()
                    candidates.addAll(loaded)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Invalid formula_candidates.json, ignoring", t)
            }
        } else {
            writeTextSafe(candFile, "[]")
        }
    }

    private fun readBucket(obj: JSONObject?): BucketStats {
        if (obj == null) return BucketStats()
        return BucketStats(
            wins = obj.optInt("wins", 0).coerceAtLeast(0),
            losses = obj.optInt("losses", 0).coerceAtLeast(0),
            skips = obj.optInt("skips", 0).coerceAtLeast(0),
            netUnits = obj.optDouble("netUnits", 0.0).let { if (it.isFinite()) it else 0.0 }
        )
    }

    private fun persistFormulaAndCandidatesAsync() {
        ioExecutor?.execute { persistFormulaAndCandidatesSync() }
    }

    private fun persistFormulaAndCandidatesSync() {
        val dir = resolveModulesDir()
        val fText: String
        val cText: String
        synchronized(stateLock) {
            fText = activeFormula.toJson().toString(2)
            val arr = JSONArray()
            candidates.forEach { arr.put(it.toJson()) }
            cText = arr.toString(2)
        }
        writeTextSafe(File(dir, FILE_FORMULA), fText)
        writeTextSafe(File(dir, FILE_CANDIDATES), cText)
    }

    private fun appendReviewJsonl(line: String) {
        try {
            val f = File(resolveModulesDir(), FILE_REVIEWS)
            f.appendText(line.replace("\n", " ") + "\n", Charsets.UTF_8)
        } catch (t: Throwable) {
            Log.w(TAG, "appendReviewJsonl failed", t)
        }
    }

    private fun writeTextSafe(target: File, content: String) {
        try {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "writeTextSafe failed: ${target.name}", t)
        }
    }

    private fun stripCodeFences(raw: String): String {
        val t = raw.trim()
        if (!t.startsWith("```")) return t
        val firstNl = t.indexOf('\n')
        val lastFence = t.lastIndexOf("```")
        return if (firstNl > 0 && lastFence > firstNl) {
            t.substring(firstNl + 1, lastFence).trim()
        } else {
            t
        }
    }

    private fun getOrCreateSecretKey(): SecretKey? {
        return try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            kg.init(spec)
            kg.generateKey()
        } catch (t: Throwable) {
            Log.w(TAG, "Keystore unavailable", t)
            null
        }
    }

    private fun encryptSecret(plain: String): String? {
        return try {
            val key = getOrCreateSecretKey() ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ct, 0, combined, iv.size, ct.size)
            Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (t: Throwable) {
            Log.w(TAG, "encryptSecret failed", t)
            null
        }
    }

    private fun readGeminiApiKey(): String {
        val enc = prefs.getString(PREF_KEY_ENC, null)
        if (!enc.isNullOrBlank()) {
            try {
                val key = getOrCreateSecretKey()
                if (key != null) {
                    val combined = Base64.decode(enc, Base64.NO_WRAP)
                    if (combined.size > 12) {
                        val iv = combined.copyOfRange(0, 12)
                        val ct = combined.copyOfRange(12, combined.size)
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                        return String(cipher.doFinal(ct), Charsets.UTF_8)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "decryptSecret failed", t)
            }
        }
        return sessionApiKeyFallback
    }
}
