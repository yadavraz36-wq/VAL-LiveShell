package com.`val`.liveshell

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.ArrayDeque
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArraySet

/**
 * VAL OS v5.0 — Primary Control Engine (10s Predik Rounds Only)
 *
 * Strictly implements the sealed v5.0 Master Spec with zero LLM calls on the hot path:
 * - Scope: 10s rounds ONLY, trigger timing strictly at t - 2s before LOCK.
 * - Macro Guard (15m + 24h): Quiet on normal days; active ONLY during unusual days
 *   (e.g., ~$5,000 24h move, excessive 15m range, or extreme order storm).
 * - Validator (5m): Verifies that the 1m momentum is clean and non-anomalous.
 * - Direct Move Input (1m): Drives directional bias for the next 10s round.
 * - 1s Stability Gate:
 *     * Double-sided intra-second wick chop or BAD_JUMP/basis reset => DISCONTINUE/SKIP.
 *     * Valid sequence: 3-4s flat base -> sudden directional spike -> 2-3s hold.
 * - 3-Pillar Decision: Raw feeds (Binance primary + Bybit/OKX cross) + Candle behaviour
 *   + Live Screenshot Speed & Tape Velocity (detects absorption traps & glitch spikes).
 * - Dynamic Opposite Print Rule: Evaluates order tape velocity + CVD/hold alignment
 *   (fast aligned tape can continue; fast opposite reversal skips; stale prints age out).
 * - Pool / Odds Guard: Computes single max-bet (INR 500) multiplier slippage impact.
 * - Mausam Tagging: CLEAR / THIN / DRIFT / STORM (IST clock, weekends, news_calendar.json,
 *   live spikes) with independent persisted W / L / S scoreboards.
 */
class ControlEngineV5(context: Context) {

    enum class Side { UP, DOWN, NONE }

    enum class Action { WAIT, UP, DOWN, SKIP, DISCONTINUE }

    enum class Mausam { CLEAR, THIN, DRIFT, STORM }

    enum class SequenceStage {
        IDLE,
        CHOP_BLOCKED,
        BAD_JUMP_BLOCKED,
        BASE_BUILDING,
        SPIKE_DETECTED,
        HOLD_CONFIRMING,
        HOLD_CONFIRMED
    }

    data class Candle1s(
        val epochSec: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val volumeUsd: Double,
        val buyVolumeUsd: Double,
        val sellVolumeUsd: Double,
        val cvdEnd: Double,
        val tradeCount: Int
    ) {
        val range: Double get() = Math.max(0.0, high - low)
        val body: Double get() = Math.abs(close - open)
        val upperWick: Double get() = Math.max(0.0, high - Math.max(open, close))
        val lowerWick: Double get() = Math.max(0.0, Math.min(open, close) - low)
        val isBullish: Boolean get() = close >= open
        val deltaUsd: Double get() = buyVolumeUsd - sellVolumeUsd
    }

    data class MultiTimeframeSnapshot(
        val oneMinOpen: Double,
        val oneMinClose: Double,
        val oneMinRangeUsd: Double,
        val oneMinAvgVolumePerSec: Double,
        val fiveMinOpen: Double,
        val fiveMinClose: Double,
        val fiveMinAvg1mRangeUsd: Double,
        val fiveMinFlipCount: Int,
        val fiveMinAvgVolumePerSec: Double,
        val fifteenMinOpen: Double,
        val fifteenMinClose: Double,
        val fifteenMinRangeUsd: Double,
        val twentyFourHourMoveUsd: Double,
        val twentyFourHourRangeUsd: Double,
        val currentOrderRateRatio: Double,
        val updatedAtMs: Long
    )

    data class OrderFlowSnapshot(
        val binancePrice: Double,
        val bybitPrice: Double = Double.NaN,
        val okxPrice: Double = Double.NaN,
        val aggrDisplayPrice: Double = Double.NaN,
        val cvdNow: Double,
        val cvdDelta3s: Double,
        val cvdDelta1s: Double,
        val buyFillsUsd3s: Double,
        val sellFillsUsd3s: Double,
        val buyFillCount3s: Int,
        val sellFillCount3s: Int,
        val recentLiqSameSideUsd: Double = 0.0,
        val recentLiqOppSideUsd: Double = 0.0,
        val lastLargeBuyUsd: Double = 0.0,
        val lastLargeBuyEpochMs: Long = 0L,
        val lastLargeSellUsd: Double = 0.0,
        val lastLargeSellEpochMs: Long = 0L,
        val recentTapeUsdPerSec: Double = 0.0,
        val recentPrintsPerSec: Double = 0.0,
        val feedLatencyMs: Long = 0L,
        val feedJumpDetected: Boolean = false,
        val updatedAtMs: Long
    )

    data class VisualSnapshot(
        val available: Boolean = false,
        val predikSynced: Boolean = false,
        val aggrSynced: Boolean = false,
        val wrongTab: Boolean = false,
        val obstructed: Boolean = false,
        val visualSpikeSide: Side = Side.NONE,
        val visualSpikeSpeedPxPerSec: Double = 0.0,
        val visualNormalizedMoveUsdPerSec: Double = 0.0,
        val visualRetractionRatio: Double = 0.0,
        val visualCvdSlope: Double = 0.0,
        val tapeScrollSpeedNorm: Double = 0.0, // 0.0 = stagnant, 1.0 = fast, >1.5 = burst
        val tapeColorBias: Double = 0.0,       // -1.0 red .. +1.0 green
        val tapeGlowDensity: Double = 0.0,
        val doubleWickVisualFlag: Boolean = false,
        val visualAxisJumpFlag: Boolean = false,
        val updatedAtMs: Long = 0L
    )

    data class PredikRoundSnapshot(
        val roundId: String,
        val tabSeconds: Int,
        val phase: String, // "PREDICT", "DUELING", "RESULTS", "UNKNOWN"
        val remainingToLockMs: Long,
        val lockEpochMs: Long,
        val settlePrice: Double,
        val livePrice: Double,
        val poolInr: Double,
        val upMultiplier: Double,
        val downMultiplier: Double,
        val synced: Boolean,
        val updatedAtMs: Long
    )

    data class Config(
        val triggerLeadMs: Long = 2_000L,
        val triggerEarlyTolMs: Long = 450L,
        val triggerLateGraceMs: Long = 350L,

        // Macro Unusual Day Guard (15m + 24h) — quiet on normal days
        val unusual24hMoveUsd: Double = 5_000.0,
        val unusual15mRangeUsd: Double = 1_200.0,
        val unusualOrderRateRatio: Double = 2.8,
        val skipOnMacroStorm: Boolean = true,

        // 5m Cleanliness / Validator
        val max1mTo5mRangeRatio: Double = 2.6,
        val max5mFlips: Int = 5,

        // 1m Direct Move
        val min1mMoveUsd: Double = 4.0,
        val require1mAlignment: Boolean = true,

        // 1s Stability Gate & BAD_JUMP Guard
        val minDoubleWickUsd: Double = 6.0,
        val minChopRangeUsd: Double = 16.0,
        val maxBodyToRangeForChop: Double = 0.35,
        val badJumpThresholdUsd: Double = 32.0,
        val minCvdForJumpUsd: Double = 25_000.0,
        val maxExchangeBasisGapUsd: Double = 35.0,
        val maxBasisStepJumpUsd: Double = 22.0,

        // Base -> Spike -> Hold Sequence
        val minBaseSeconds: Int = 3,
        val maxBaseSeconds: Int = 5,
        val maxBaseRangeUsd: Double = 12.0,
        val maxBaseCvdAbsUsd: Double = 90_000.0,
        val minSpikeUsd: Double = 8.0,
        val minHoldSeconds: Int = 2,
        val maxHoldSeconds: Int = 4,
        val maxHoldRangeUsd: Double = 10.0,
        val maxHoldRetraceFraction: Double = 0.45,

        // 3-Pillar Tape & Visual Cross-Check
        val minTapeFillRatioBias: Double = 0.56,
        val minTapeFillsCount3s: Int = 2,
        val absorptionMinPriceMoveUsd: Double = 2.5,
        val absorptionTapeUsdThreshold: Double = 180_000.0,
        val maxVisualRetractionRatio: Double = 0.50,
        val minVisualSpikeSpeedPxPerSec: Double = 18.0,

        // Dynamic Opposite Print & Tape Speed Rule
        val notableOppositePrintUsd: Double = 250_000.0,
        val printAgeOutMs: Long = 10_000L,
        val fastTapeNormThreshold: Double = 1.0,
        val fastTapeUsdPerSecThreshold: Double = 220_000.0,

        // Pool & Odds Guard (Predik 10s max single bet = INR 500)
        val maxSingleBetInr: Double = 500.0,
        val minAcceptableOdds: Double = 1.50,
        val skipOnOddsCollapse: Boolean = true,

        // Feed freshness
        val maxFeedLatencyMs: Long = 1_500L,
        val maxSnapshotStaleMs: Long = 1_800L
    )

    data class NewsEvent(
        val name: String,
        val startMs: Long,
        val endMs: Long,
        val severity: Mausam
    )

    data class Decision(
        val roundId: String,
        val action: Action,
        val side: Side,
        val locked: Boolean,
        val isFinalAtTrigger: Boolean,
        val mausam: Mausam,
        val macroGuardActive: Boolean,
        val sequenceStage: SequenceStage,
        val confidence: Double,
        val primaryReason: String,
        val reasonCodes: List<String>,
        val oneMinMoveUsd: Double,
        val oneMinSide: Side,
        val spikeUsd: Double,
        val spikeSide: Side,
        val baseSeconds: Int,
        val holdSeconds: Int,
        val projectedMultAfterMaxBet: Double,
        val breakEvenWinRatePct: Double,
        val liqFuelAligned: Boolean,
        val oppositePrintRuleState: String,
        val remainingToLockMs: Long,
        val lockEpochMs: Long,
        val referencePrice: Double,
        val timestampMs: Long,
        val featureVector: JSONObject
    ) {
        fun toJson(): JSONObject {
            val codes = JSONArray()
            for (c in reasonCodes) codes.put(c)
            return JSONObject().apply {
                put("roundId", roundId)
                put("action", action.name)
                put("side", side.name)
                put("locked", locked)
                put("isFinalAtTrigger", isFinalAtTrigger)
                put("mausam", mausam.name)
                put("macroGuardActive", macroGuardActive)
                put("sequenceStage", sequenceStage.name)
                put("confidence", round2(confidence))
                put("primaryReason", primaryReason)
                put("reasonCodes", codes)
                put("oneMinMoveUsd", round2(oneMinMoveUsd))
                put("oneMinSide", oneMinSide.name)
                put("spikeUsd", round2(spikeUsd))
                put("spikeSide", spikeSide.name)
                put("baseSeconds", baseSeconds)
                put("holdSeconds", holdSeconds)
                put("projectedMultAfterMaxBet", round2(projectedMultAfterMaxBet))
                put("breakEvenWinRatePct", round2(breakEvenWinRatePct))
                put("liqFuelAligned", liqFuelAligned)
                put("oppositePrintRuleState", oppositePrintRuleState)
                put("remainingToLockMs", remainingToLockMs)
                put("lockEpochMs", lockEpochMs)
                put("referencePrice", round2(referencePrice))
                put("timestampMs", timestampMs)
                put("features", featureVector)
            }
        }
    }

    data class BucketStats(
        var wins: Int = 0,
        var losses: Int = 0,
        var skips: Int = 0,
        var pushes: Int = 0,
        var stableHoldWins: Int = 0,
        var stableHoldLosses: Int = 0,
        var totalExecutedPnlUnits: Double = 0.0
    ) {
        val executed: Int get() = wins + losses
        val winRatePct: Double
            get() = if (executed == 0) 0.0 else (wins * 100.0) / executed
        val stableHoldExecuted: Int get() = stableHoldWins + stableHoldLosses
        val stableHoldWinRatePct: Double
            get() = if (stableHoldExecuted == 0) 0.0 else (stableHoldWins * 100.0) / stableHoldExecuted

        fun toJson(): JSONObject = JSONObject().apply {
            put("wins", wins)
            put("losses", losses)
            put("skips", skips)
            put("pushes", pushes)
            put("executed", executed)
            put("winRatePct", round2(winRatePct))
            put("stableHoldWins", stableHoldWins)
            put("stableHoldLosses", stableHoldLosses)
            put("stableHoldExecuted", stableHoldExecuted)
            put("stableHoldWinRatePct", round2(stableHoldWinRatePct))
            put("pnlUnits", round2(totalExecutedPnlUnits))
            put("edge80Candidate", executed >= 50 && winRatePct >= 80.0)
        }
    }

    private data class PendingRecord(
        val roundId: String,
        val side: Side,
        val action: Action,
        val mausam: Mausam,
        val wasStableHold: Boolean,
        val lockedOdds: Double,
        val lockEpochMs: Long,
        val decisionRefPrice: Double,
        val primaryReason: String
    )

    companion object {
        private const val LEDGER_FILE = "val_v5_control_ledger.json"
        private const val NEWS_CALENDAR_FILE = "news_calendar.json"
        private const val MAX_CANDLES_1S = 180
        private const val MAX_PENDING_CACHE = 400
        private const val MAX_RECENT_SETTLED = 250
        private const val TARGET_EDGE_PCT = 80.0
        private const val IST_ZONE = "Asia/Kolkata"

        private fun safeDouble(v: Double): Double = if (v.isFinite()) v else 0.0
        private fun round2(v: Double): Double = Math.round(safeDouble(v) * 100.0) / 100.0
        private fun round4(v: Double): Double = Math.round(safeDouble(v) * 10000.0) / 10000.0
    }

    private val appContext: Context = context.applicationContext
    private val lock = Any()
    private val istTz: TimeZone = TimeZone.getTimeZone(IST_ZONE)
    private val listeners = CopyOnWriteArraySet<(Decision) -> Unit>()

    @Volatile private var config = Config()
    @Volatile private var manualPaused = false
    @Volatile private var killSwitch = false

    private val candles1s = ArrayDeque<Candle1s>(MAX_CANDLES_1S + 4)
    private var lastBasisGapUsd: Double = Double.NaN
    private var lastBasisGapMs: Long = 0L

    private var latestMtf: MultiTimeframeSnapshot? = null
    private var latestOrderFlow: OrderFlowSnapshot? = null
    private var latestVisual: VisualSnapshot = VisualSnapshot()
    private var latestPredik: PredikRoundSnapshot? = null
    private var lastDecision: Decision? = null

    private val newsEvents = ArrayList<NewsEvent>()
    private val lockedRoundDecisions = HashMap<String, Decision>()
    private val lockedRoundOrder = ArrayDeque<String>(MAX_PENDING_CACHE)
    private val pendingSettlements = HashMap<String, PendingRecord>()
    private val settledHistory = ArrayDeque<JSONObject>(MAX_RECENT_SETTLED)

    private val buckets = HashMap<Mausam, BucketStats>().apply {
        for (m in Mausam.values()) put(m, BucketStats())
    }
    private val overallStats = BucketStats()

    init {
        loadNewsCalendarLocked()
        loadLedgerLocked()
    }

    fun addDecisionListener(listener: (Decision) -> Unit) {
        listeners.add(listener)
    }

    fun removeDecisionListener(listener: (Decision) -> Unit) {
        listeners.remove(listener)
    }

    fun updateConfig(newConfig: Config) {
        synchronized(lock) {
            config = newConfig
        }
    }

    fun getConfig(): Config = config

    fun setManualPaused(paused: Boolean) {
        synchronized(lock) { manualPaused = paused }
    }

    fun triggerKillSwitch() {
        synchronized(lock) { killSwitch = true }
    }

    fun clearKillSwitch() {
        synchronized(lock) { killSwitch = false }
    }

    fun reloadNewsCalendar(): Int {
        synchronized(lock) {
            return loadNewsCalendarLocked()
        }
    }

    fun pushCandle1s(candle: Candle1s) {
        synchronized(lock) {
            if (candles1s.isNotEmpty() && candles1s.last().epochSec == candle.epochSec) {
                candles1s.removeLast()
            } else if (candles1s.isNotEmpty() && candle.epochSec < candles1s.last().epochSec) {
                return
            }
            candles1s.addLast(candle)
            while (candles1s.size > MAX_CANDLES_1S) {
                candles1s.removeFirst()
            }
        }
    }

    fun updateMultiTimeframe(snapshot: MultiTimeframeSnapshot) {
        synchronized(lock) { latestMtf = snapshot }
    }

    fun updateOrderFlow(snapshot: OrderFlowSnapshot) {
        synchronized(lock) { latestOrderFlow = snapshot }
    }

    fun updateVisualSnapshot(snapshot: VisualSnapshot) {
        synchronized(lock) { latestVisual = snapshot }
    }

    fun updatePredikRound(snapshot: PredikRoundSnapshot) {
        synchronized(lock) { latestPredik = snapshot }
    }

    /**
     * Evaluates current state strictly for 10s rounds.
     * - Before t - 2s: returns live WAIT/preview decision (does NOT lock yet).
     * - At t - 2s window: locks ONE immutable decision per roundId.
     * - Zero LLM / network calls: pure deterministic math.
     */
    fun evaluate(nowMs: Long = System.currentTimeMillis()): Decision {
        val emit: Decision
        val shouldNotify: Boolean
        synchronized(lock) {
            val cfg = config
            val predik = latestPredik
            val flow = latestOrderFlow
            val mtf = latestMtf
            val vis = latestVisual

            val roundId = predik?.roundId ?: "NO_ROUND"
            val existingLocked = if (roundId != "NO_ROUND") lockedRoundDecisions[roundId] else null
            if (existingLocked != null && existingLocked.locked) {
                lastDecision = existingLocked
                return existingLocked
            }

            val result = evaluateInternalLocked(nowMs, cfg, predik, flow, mtf, vis)
            emit = result
            shouldNotify = result.isFinalAtTrigger || lastDecision?.roundId != result.roundId ||
                lastDecision?.action != result.action || lastDecision?.sequenceStage != result.sequenceStage

            if (result.locked && roundId != "NO_ROUND") {
                lockedRoundDecisions[roundId] = result
                lockedRoundOrder.addLast(roundId)
                while (lockedRoundOrder.size > MAX_PENDING_CACHE) {
                    val oldest = lockedRoundOrder.removeFirst()
                    lockedRoundDecisions.remove(oldest)
                }

                // Store for real synced settlement ONLY when round sync was clean
                val syncClean = predik != null && predik.synced && predik.tabSeconds == 10 &&
                    !vis.wrongTab && !vis.obstructed
                if (syncClean) {
                    val odds = when (result.side) {
                        Side.UP -> predik!!.upMultiplier
                        Side.DOWN -> predik!!.downMultiplier
                        Side.NONE -> 0.0
                    }
                    pendingSettlements[roundId] = PendingRecord(
                        roundId = roundId,
                        side = result.side,
                        action = result.action,
                        mausam = result.mausam,
                        wasStableHold = result.sequenceStage == SequenceStage.HOLD_CONFIRMED,
                        lockedOdds = odds,
                        lockEpochMs = result.lockEpochMs,
                        decisionRefPrice = result.referencePrice,
                        primaryReason = result.primaryReason
                    )
                }
            }

            lastDecision = emit
        }

        if (shouldNotify) {
            for (listener in listeners) {
                try {
                    listener(emit)
                } catch (_: Throwable) {
                }
            }
        }
        return emit
    }

    /**
     * Settles a locked round using REAL Predik lockPrice & settlePrice.
     * Refuses to score unsynced or unknown rounds (no fake scoring).
     */
    fun recordRoundResult(
        roundId: String,
        lockPrice: Double,
        settlePrice: Double,
        synced: Boolean,
        settledAtMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!synced || roundId.isBlank() || !lockPrice.isFinite() || !settlePrice.isFinite()) {
            return false
        }

        synchronized(lock) {
            val pending = pendingSettlements.remove(roundId) ?: return false
            val mausamBucket = buckets[pending.mausam] ?: BucketStats().also { buckets[pending.mausam] = it }

            val actualSide = when {
                settlePrice > lockPrice -> Side.UP
                settlePrice < lockPrice -> Side.DOWN
                else -> Side.NONE
            }

            val outcome: String
            when {
                pending.action != Action.UP && pending.action != Action.DOWN -> {
                    mausamBucket.skips++
                    overallStats.skips++
                    outcome = "SKIP"
                }
                actualSide == Side.NONE -> {
                    mausamBucket.pushes++
                    overallStats.pushes++
                    outcome = "PUSH"
                }
                actualSide == pending.side -> {
                    val netUnit = if (pending.lockedOdds > 1.0) pending.lockedOdds - 1.0 else 0.95
                    mausamBucket.wins++
                    overallStats.wins++
                    mausamBucket.totalExecutedPnlUnits += netUnit
                    overallStats.totalExecutedPnlUnits += netUnit
                    if (pending.wasStableHold) {
                        mausamBucket.stableHoldWins++
                        overallStats.stableHoldWins++
                    }
                    outcome = "WIN"
                }
                else -> {
                    mausamBucket.losses++
                    overallStats.losses++
                    mausamBucket.totalExecutedPnlUnits -= 1.0
                    overallStats.totalExecutedPnlUnits -= 1.0
                    if (pending.wasStableHold) {
                        mausamBucket.stableHoldLosses++
                        overallStats.stableHoldLosses++
                    }
                    outcome = "LOSS"
                }
            }

            val entry = JSONObject().apply {
                put("roundId", roundId)
                put("outcome", outcome)
                put("predSide", pending.side.name)
                put("actualSide", actualSide.name)
                put("mausam", pending.mausam.name)
                put("wasStableHold", pending.wasStableHold)
                put("lockPrice", round2(lockPrice))
                put("settlePrice", round2(settlePrice))
                put("moveUsd", round2(settlePrice - lockPrice))
                put("lockedOdds", round2(pending.lockedOdds))
                put("reason", pending.primaryReason)
                put("settledAtMs", settledAtMs)
            }
            settledHistory.addLast(entry)
            while (settledHistory.size > MAX_RECENT_SETTLED) {
                settledHistory.removeFirst()
            }

            saveLedgerLocked()
            return true
        }
    }

    fun getCurrentMausam(nowMs: Long = System.currentTimeMillis()): Mausam {
        synchronized(lock) {
            val macroActive = isMacroUnusualDayLocked(latestMtf, config)
            return computeMausamLocked(nowMs, macroActive, latestOrderFlow, config)
        }
    }

    fun getLastDecision(): Decision? = synchronized(lock) { lastDecision }

    fun getScoreboardJson(): String {
        synchronized(lock) {
            return buildScoreboardJsonLocked().toString()
        }
    }

    fun getStatusJson(): String {
        synchronized(lock) {
            val macroActive = isMacroUnusualDayLocked(latestMtf, config)
            val mausam = computeMausamLocked(System.currentTimeMillis(), macroActive, latestOrderFlow, config)
            return JSONObject().apply {
                put("engine", "ControlEngineV5")
                put("targetEdgePct", TARGET_EDGE_PCT)
                put("manualPaused", manualPaused)
                put("killSwitch", killSwitch)
                put("activeMausam", mausam.name)
                put("macroGuardActive", macroActive)
                put("candles1sBuffered", candles1s.size)
                put("newsEventsLoaded", newsEvents.size)
                put("pendingSettlements", pendingSettlements.size)
                put("lastDecision", lastDecision?.toJson() ?: JSONObject.NULL)
                put("scoreboard", buildScoreboardJsonLocked())
            }.toString()
        }
    }

    private fun evaluateInternalLocked(
        nowMs: Long,
        cfg: Config,
        predik: PredikRoundSnapshot?,
        flow: OrderFlowSnapshot?,
        mtf: MultiTimeframeSnapshot?,
        vis: VisualSnapshot
    ): Decision {
        val reasons = ArrayList<String>()
        val macroGuardActive = isMacroUnusualDayLocked(mtf, cfg)
        val mausam = computeMausamLocked(nowMs, macroGuardActive, flow, cfg)

        val roundId = predik?.roundId ?: "NO_ROUND"
        val remainingMs = predik?.remainingToLockMs ?: -1L
        val lockEpochMs = predik?.lockEpochMs ?: 0L
        val refPrice = flow?.binancePrice?.takeIf { it.isFinite() } ?: (predik?.livePrice ?: 0.0)

        // 0. Kill-switch / pause checks
        if (killSwitch) {
            return buildEarlyDecision(roundId, Action.SKIP, Side.NONE, false, false, mausam,
                macroGuardActive, SequenceStage.IDLE, "KILL_SWITCH", listOf("KILL_SWITCH"),
                remainingMs, lockEpochMs, refPrice, nowMs)
        }
        if (manualPaused) {
            return buildEarlyDecision(roundId, Action.SKIP, Side.NONE, false, false, mausam,
                macroGuardActive, SequenceStage.IDLE, "MANUAL_PAUSE", listOf("MANUAL_PAUSE"),
                remainingMs, lockEpochMs, refPrice, nowMs)
        }

        // 1. Sync & tab guards (no scoring when unsynced)
        if (predik == null || !predik.synced) {
            return buildEarlyDecision(roundId, Action.SKIP, Side.NONE, false, false, mausam,
                macroGuardActive, SequenceStage.IDLE, "NO_SYNC", listOf("NO_SYNC"),
                remainingMs, lockEpochMs, refPrice, nowMs)
        }
        if (predik.tabSeconds != 10 || vis.wrongTab) {
            return buildEarlyDecision(roundId, Action.SKIP, Side.NONE, false, false, mausam,
                macroGuardActive, SequenceStage.IDLE, "WRONG_TAB_NOT_10S", listOf("WRONG_TAB_NOT_10S"),
                remainingMs, lockEpochMs, refPrice, nowMs)
        }
        if (vis.obstructed) {
            return buildEarlyDecision(roundId, Action.SKIP, Side.NONE, false, false, mausam,
                macroGuardActive, SequenceStage.IDLE, "OBSTRUCTED", listOf("OBSTRUCTED"),
                remainingMs, lockEpochMs, refPrice, nowMs)
        }
        if (!predik.phase.equals("PREDICT", ignoreCase = true)) {
            return buildEarlyDecision(roundId, Action.WAIT, Side.NONE, false, false, mausam,
                macroGuardActive, SequenceStage.IDLE, "PHASE_${predik.phase}", listOf("NOT_PREDICT_PHASE"),
                remainingMs, lockEpochMs, refPrice, nowMs)
        }

        // Timing window check strictly around t - 2s
        val inTriggerWindow = remainingMs in (cfg.triggerLeadMs - cfg.triggerLateGraceMs)..(cfg.triggerLeadMs + cfg.triggerEarlyTolMs)
        val isTooLate = remainingMs < (cfg.triggerLeadMs - cfg.triggerLateGraceMs)
        val isPreview = remainingMs > (cfg.triggerLeadMs + cfg.triggerEarlyTolMs)

        if (isTooLate) {
            return buildEarlyDecision(roundId, Action.SKIP, Side.NONE, true, true, mausam,
                macroGuardActive, SequenceStage.IDLE, "TOO_LATE_AFTER_T_MINUS_2S",
                listOf("TOO_LATE_AFTER_T_MINUS_2S"), remainingMs, lockEpochMs, refPrice, nowMs)
        }

        // Raw feeds & MTF availability / staleness
        if (flow == null || !flow.binancePrice.isFinite() || (nowMs - flow.updatedAtMs) > cfg.maxSnapshotStaleMs) {
            reasons.add("FEED_STALE_OR_MISSING")
            return buildEarlyDecision(roundId, if (inTriggerWindow) Action.SKIP else Action.WAIT, Side.NONE,
                inTriggerWindow, inTriggerWindow, mausam, macroGuardActive, SequenceStage.IDLE,
                "FEED_STALE_OR_MISSING", reasons, remainingMs, lockEpochMs, refPrice, nowMs)
        }
        if (flow.feedLatencyMs > cfg.maxFeedLatencyMs) {
            reasons.add("FEED_HIGH_LATENCY")
        }
        if (mtf == null || (nowMs - mtf.updatedAtMs) > 5_000L) {
            reasons.add("MTF_MISSING_OR_STALE")
            return buildEarlyDecision(roundId, if (inTriggerWindow) Action.SKIP else Action.WAIT, Side.NONE,
                inTriggerWindow, inTriggerWindow, mausam, macroGuardActive, SequenceStage.IDLE,
                "MTF_MISSING_OR_STALE", reasons, remainingMs, lockEpochMs, refPrice, nowMs)
        }

        // 2. Feed / Basis Jump Guard (32314.mp4 @ 00:34 pattern)
        val basisCheck = checkFeedJumpLocked(flow, vis, cfg, nowMs)
        if (basisCheck != null) {
            reasons.add(basisCheck)
            return buildEarlyDecision(roundId, if (inTriggerWindow) Action.DISCONTINUE else Action.WAIT, Side.NONE,
                inTriggerWindow, inTriggerWindow, mausam, macroGuardActive, SequenceStage.BAD_JUMP_BLOCKED,
                basisCheck, reasons, remainingMs, lockEpochMs, refPrice, nowMs)
        }

        // 3. 1s Double-Sided Wick Chop Gate (immediate DISCONTINUE)
        val recentCandles = candles1s.toList()
        if (check1sDoubleWickChop(recentCandles, vis, cfg)) {
            reasons.add("WICK_CHOP_1S")
            return buildEarlyDecision(roundId, if (inTriggerWindow) Action.DISCONTINUE else Action.WAIT, Side.NONE,
                inTriggerWindow, inTriggerWindow, mausam, macroGuardActive, SequenceStage.CHOP_BLOCKED,
                "WICK_CHOP_1S", reasons, remainingMs, lockEpochMs, refPrice, nowMs)
        }

        // 4. Macro Unusual Day Guard (15m + 24h) — active ONLY on unusual days
        if (macroGuardActive) {
            reasons.add("MACRO_UNUSUAL_DAY_ACTIVE")
            if (cfg.skipOnMacroStorm) {
                return buildEarlyDecision(roundId, if (inTriggerWindow) Action.SKIP else Action.WAIT, Side.NONE,
                    inTriggerWindow, inTriggerWindow, mausam, true, SequenceStage.IDLE,
                    "MACRO_UNUSUAL_DAY_SKIP", reasons, remainingMs, lockEpochMs, refPrice, nowMs)
            }
        }

        // 5. 5m Validator / Cleanliness Check (ensures 1m has no unusual behaviour)
        val oneMinMoveUsd = mtf.oneMinClose - mtf.oneMinOpen
        val oneMinSide = when {
            oneMinMoveUsd >= cfg.min1mMoveUsd -> Side.UP
            oneMinMoveUsd <= -cfg.min1mMoveUsd -> Side.DOWN
            else -> Side.NONE
        }
        val ratio1mTo5m = if (mtf.fiveMinAvg1mRangeUsd > 0.01) {
            mtf.oneMinRangeUsd / mtf.fiveMinAvg1mRangeUsd
        } else {
            1.0
        }
        val fiveMinClean = (ratio1mTo5m <= cfg.max1mTo5mRangeRatio) && (mtf.fiveMinFlipCount <= cfg.max5mFlips)
        if (ratio1mTo5m > cfg.max1mTo5mRangeRatio) reasons.add("UNUSUAL_1M_IN_5M")
        if (mtf.fiveMinFlipCount > cfg.max5mFlips) reasons.add("CHOPPY_5M")

        // 6. 1s Sequence: 3-4s Flat Base -> Sudden Spike -> 2-3s Hold
        val seq = detectBaseSpikeHold(recentCandles, cfg)

        // 7. Dynamic Opposite Print & Tape Speed Check
        val oppPrintState = evaluateOppositePrintRule(seq.spikeSide, flow, vis, cfg, nowMs)

        // 8. Pool / Odds Collapse Guard (Predik max INR 500 single-bet slippage)
        val targetSideForOdds = if (seq.spikeSide != Side.NONE) seq.spikeSide else oneMinSide
        val targetMult = when (targetSideForOdds) {
            Side.UP -> predik.upMultiplier
            Side.DOWN -> predik.downMultiplier
            Side.NONE -> 0.0
        }
        val oppMult = when (targetSideForOdds) {
            Side.UP -> predik.downMultiplier
            Side.DOWN -> predik.upMultiplier
            Side.NONE -> 0.0
        }
        val projMult = calculateProjectedMultiplier(predik.poolInr, targetMult, oppMult, cfg.maxSingleBetInr)
        val breakEvenPct = if (projMult > 1.0) (100.0 / projMult) else 100.0
        val oddsCollapsed = targetSideForOdds != Side.NONE && projMult > 0.0 && projMult < cfg.minAcceptableOdds

        // 9. 3-Pillar Checks (Raw Feeds + Candle Behaviour + Visual Screenshot Speed)
        val totalFills3s = flow.buyFillsUsd3s + flow.sellFillsUsd3s
        val buyShare3s = if (totalFills3s > 0.0) flow.buyFillsUsd3s / totalFills3s else 0.5
        val sellShare3s = 1.0 - buyShare3s
        val tapeAligned = when (seq.spikeSide) {
            Side.UP -> buyShare3s >= cfg.minTapeFillRatioBias && flow.buyFillCount3s >= cfg.minTapeFillsCount3s && flow.cvdDelta3s >= 0.0
            Side.DOWN -> sellShare3s >= cfg.minTapeFillRatioBias && flow.sellFillCount3s >= cfg.minTapeFillsCount3s && flow.cvdDelta3s <= 0.0
            Side.NONE -> false
        }

        // Absorption trap: heavy tape one side while candle refuses to move or goes opposite
        val recentMove3s = if (recentCandles.size >= 4) {
            recentCandles.last().close - recentCandles[recentCandles.size - 4].close
        } else {
            0.0
        }
        val absorptionTrap = (seq.spikeSide == Side.UP && flow.buyFillsUsd3s >= cfg.absorptionTapeUsdThreshold && recentMove3s < cfg.absorptionMinPriceMoveUsd) ||
            (seq.spikeSide == Side.DOWN && flow.sellFillsUsd3s >= cfg.absorptionTapeUsdThreshold && recentMove3s > -cfg.absorptionMinPriceMoveUsd)

        // Visual screenshot speed confirmation (optional if screenshot pipeline temporarily warming)
        val visualUsable = vis.available && vis.aggrSynced && (nowMs - vis.updatedAtMs) <= cfg.maxSnapshotStaleMs
        val visualOk = if (!visualUsable) {
            true // Soft pass in preview; recorded in reason codes
        } else {
            val sideOk = vis.visualSpikeSide == Side.NONE || vis.visualSpikeSide == seq.spikeSide
            val retraceOk = vis.visualRetractionRatio <= cfg.maxVisualRetractionRatio
            val speedOk = vis.visualSpikeSpeedPxPerSec <= 0.0 || vis.visualSpikeSpeedPxPerSec >= cfg.minVisualSpikeSpeedPxPerSec
            sideOk && retraceOk && speedOk
        }

        val liqFuelAligned = when (seq.spikeSide) {
            Side.UP -> flow.recentLiqSameSideUsd >= 50_000.0
            Side.DOWN -> flow.recentLiqSameSideUsd >= 50_000.0
            Side.NONE -> false
        }

        // Build unified mathematical feature vector for Archive + Challenger Lab
        val fv = JSONObject().apply {
            put("oneMinMoveUsd", round2(oneMinMoveUsd))
            put("oneMinRangeUsd", round2(mtf.oneMinRangeUsd))
            put("ratio1mTo5m", round2(ratio1mTo5m))
            put("fiveMinFlipCount", mtf.fiveMinFlipCount)
            put("fifteenMinRangeUsd", round2(mtf.fifteenMinRangeUsd))
            put("twentyFourHourMoveUsd", round2(mtf.twentyFourHourMoveUsd))
            put("orderRateRatio", round2(mtf.currentOrderRateRatio))
            put("baseSeconds", seq.baseSeconds)
            put("baseRangeUsd", round2(seq.baseRangeUsd))
            put("spikeUsd", round2(seq.spikeUsd))
            put("holdSeconds", seq.holdSeconds)
            put("holdRangeUsd", round2(seq.holdRangeUsd))
            put("holdRetraceFrac", round4(seq.holdRetraceFraction))
            put("cvdDelta3s", round2(flow.cvdDelta3s))
            put("buyShare3s", round4(buyShare3s))
            put("recentTapeUsdPerSec", round2(flow.recentTapeUsdPerSec))
            put("recentPrintsPerSec", round2(flow.recentPrintsPerSec))
            put("visUsable", visualUsable)
            put("visSpikeSpeedPx", round2(vis.visualSpikeSpeedPxPerSec))
            put("visNormMoveUsdPerSec", round2(vis.visualNormalizedMoveUsdPerSec))
            put("visRetrace", round4(vis.visualRetractionRatio))
            put("visCvdSlope", round4(vis.visualCvdSlope))
            put("tapeScrollNorm", round2(vis.tapeScrollSpeedNorm))
            put("tapeColorBias", round2(vis.tapeColorBias))
            put("poolInr", round2(predik.poolInr))
            put("upMult", round2(predik.upMultiplier))
            put("downMult", round2(predik.downMultiplier))
            put("projMultMaxBet", round2(projMult))
            put("settlePrice", round2(predik.settlePrice))
            put("livePrice", round2(predik.livePrice))
            put("mausam", mausam.name)
            put("oppPrintState", oppPrintState)
        }

        // Collect all gate failures transparently (no hidden auto-filter)
        if (!fiveMinClean) reasons.add("FIVE_MIN_NOT_CLEAN")
        if (seq.stage != SequenceStage.HOLD_CONFIRMED) reasons.add("SEQ_${seq.stage.name}")
        if (seq.spikeSide == Side.NONE) reasons.add("NO_SPIKE_DIRECTION")
        if (cfg.require1mAlignment && oneMinSide != seq.spikeSide) reasons.add("ONE_MIN_MISMATCH")
        if (!tapeAligned) reasons.add("TAPE_OR_CVD_NOT_ALIGNED")
        if (absorptionTrap) reasons.add("ABSORPTION_TRAP")
        if (!visualUsable) reasons.add("VISUAL_NOT_READY")
        if (visualUsable && !visualOk) reasons.add("VISUAL_SPEED_OR_RETRACE_FAIL")
        if (oppPrintState == "OPPOSITE_TAPE_REVERSAL" || oppPrintState == "AMBIGUOUS_COUNTER_PRINT") {
            reasons.add(oppPrintState)
        }
        if (oddsCollapsed && cfg.skipOnOddsCollapse) reasons.add("ODDS_COLLAPSE_RISK")
        if (flow.feedLatencyMs > cfg.maxFeedLatencyMs) reasons.add("HIGH_LATENCY_BLOCK")

        val criticalPass = fiveMinClean &&
            seq.stage == SequenceStage.HOLD_CONFIRMED &&
            seq.spikeSide != Side.NONE &&
            (!cfg.require1mAlignment || oneMinSide == seq.spikeSide) &&
            tapeAligned &&
            !absorptionTrap &&
            visualOk &&
            oppPrintState != "OPPOSITE_TAPE_REVERSAL" &&
            oppPrintState != "AMBIGUOUS_COUNTER_PRINT" &&
            !(oddsCollapsed && cfg.skipOnOddsCollapse) &&
            flow.feedLatencyMs <= cfg.maxFeedLatencyMs

        if (criticalPass) {
            reasons.add("ALL_GATES_PASS")
            if (liqFuelAligned) reasons.add("LIQ_FUEL_ALIGNED")
            if (oppPrintState == "FAST_TAPE_CONTINUE") reasons.add("FAST_TAPE_CONTINUE")
            if (oppPrintState == "OPPOSITE_PRINT_AGED_OUT") reasons.add("OPPOSITE_PRINT_AGED_OUT")
        }

        // Confidence heuristic (pure math score 0..100 for HUD ranking; NOT a win probability claim)
        var conf = 0.0
        if (fiveMinClean) conf += 15.0
        if (seq.stage == SequenceStage.HOLD_CONFIRMED) conf += 25.0
        if (oneMinSide == seq.spikeSide && seq.spikeSide != Side.NONE) conf += 15.0
        if (tapeAligned) conf += 20.0
        if (visualUsable && visualOk) conf += 15.0
        if (liqFuelAligned) conf += 5.0
        if (oppPrintState == "FAST_TAPE_CONTINUE" || oppPrintState == "NO_OPPOSITE_PRINT" || oppPrintState == "OPPOSITE_PRINT_AGED_OUT") {
            conf += 5.0
        }
        if (absorptionTrap || oddsCollapsed) conf -= 30.0
        conf = Math.max(0.0, Math.min(100.0, conf))

        val action: Action
        val chosenSide: Side
        val locked: Boolean
        val finalFlag: Boolean
        val primaryReason: String

        if (isPreview) {
            action = Action.WAIT
            chosenSide = if (criticalPass) seq.spikeSide else Side.NONE
            locked = false
            finalFlag = false
            primaryReason = if (criticalPass) "ARMED_WAIT_T_MINUS_2S" else (reasons.firstOrNull() ?: "MONITORING")
        } else {
            locked = true
            finalFlag = true
            if (criticalPass) {
                action = if (seq.spikeSide == Side.UP) Action.UP else Action.DOWN
                chosenSide = seq.spikeSide
                primaryReason = if (liqFuelAligned) "CLEAN_HOLD_TAPE_LIQ_OK" else "CLEAN_HOLD_TAPE_OK"
            } else {
                action = Action.SKIP
                chosenSide = Side.NONE
                primaryReason = reasons.firstOrNull() ?: "FILTER_SKIP"
            }
        }

        return Decision(
            roundId = roundId,
            action = action,
            side = chosenSide,
            locked = locked,
            isFinalAtTrigger = finalFlag,
            mausam = mausam,
            macroGuardActive = macroGuardActive,
            sequenceStage = seq.stage,
            confidence = conf,
            primaryReason = primaryReason,
            reasonCodes = reasons,
            oneMinMoveUsd = oneMinMoveUsd,
            oneMinSide = oneMinSide,
            spikeUsd = seq.spikeUsd,
            spikeSide = seq.spikeSide,
            baseSeconds = seq.baseSeconds,
            holdSeconds = seq.holdSeconds,
            projectedMultAfterMaxBet = projMult,
            breakEvenWinRatePct = breakEvenPct,
            liqFuelAligned = liqFuelAligned,
            oppositePrintRuleState = oppPrintState,
            remainingToLockMs = remainingMs,
            lockEpochMs = lockEpochMs,
            referencePrice = refPrice,
            timestampMs = nowMs,
            featureVector = fv
        )
    }

    private fun checkFeedJumpLocked(
        flow: OrderFlowSnapshot,
        vis: VisualSnapshot,
        cfg: Config,
        nowMs: Long
    ): String? {
        if (flow.feedJumpDetected || vis.visualAxisJumpFlag) return "BAD_JUMP_FEED_FLAG"

        // Sudden 1s candle jump without real CVD movement
        if (candles1s.size >= 2) {
            val arr = candles1s.toList()
            val last = arr[arr.size - 1]
            val prev = arr[arr.size - 2]
            val stepMove = Math.abs(last.close - prev.close)
            val stepCvd = Math.abs(last.cvdEnd - prev.cvdEnd)
            if (stepMove >= cfg.badJumpThresholdUsd && stepCvd < cfg.minCvdForJumpUsd) {
                return "BAD_JUMP_NO_CVD"
            }
        }

        // Sudden basis jump between Binance primary and aggr.trade displayed price
        if (flow.aggrDisplayPrice.isFinite() && flow.aggrDisplayPrice > 0.0) {
            val gap = Math.abs(flow.binancePrice - flow.aggrDisplayPrice)
            if (lastBasisGapUsd.isFinite() && (nowMs - lastBasisGapMs) <= 2_500L) {
                val deltaGap = Math.abs(gap - lastBasisGapUsd)
                if (deltaGap >= cfg.maxBasisStepJumpUsd) {
                    lastBasisGapUsd = gap
                    lastBasisGapMs = nowMs
                    return "BAD_JUMP_BASIS_STEP"
                }
            }
            lastBasisGapUsd = gap
            lastBasisGapMs = nowMs
            if (gap > cfg.maxExchangeBasisGapUsd) {
                return "BASIS_GAP_EXCEEDED"
            }
        }

        // Cross-exchange sanity check when Bybit/OKX available
        if (flow.bybitPrice.isFinite() && Math.abs(flow.binancePrice - flow.bybitPrice) > cfg.maxExchangeBasisGapUsd) {
            return "EXCHANGE_DESYNC_BYBIT"
        }
        if (flow.okxPrice.isFinite() && Math.abs(flow.binancePrice - flow.okxPrice) > cfg.maxExchangeBasisGapUsd) {
            return "EXCHANGE_DESYNC_OKX"
        }

        return null
    }

    private fun check1sDoubleWickChop(
        candles: List<Candle1s>,
        vis: VisualSnapshot,
        cfg: Config
    ): Boolean {
        if (vis.doubleWickVisualFlag) return true
        if (candles.isEmpty()) return false
        val lookback = Math.min(2, candles.size)
        for (i in candles.size - lookback until candles.size) {
            val c = candles[i]
            val bodyToRange = if (c.range > 0.0) c.body / c.range else 1.0
            if (c.range >= cfg.minChopRangeUsd &&
                c.upperWick >= cfg.minDoubleWickUsd &&
                c.lowerWick >= cfg.minDoubleWickUsd &&
                bodyToRange <= cfg.maxBodyToRangeForChop
            ) {
                return true
            }
        }
        return false
    }

    private data class SequenceResult(
        val stage: SequenceStage,
        val spikeSide: Side,
        val baseSeconds: Int,
        val baseRangeUsd: Double,
        val spikeUsd: Double,
        val holdSeconds: Int,
        val holdRangeUsd: Double,
        val holdRetraceFraction: Double
    )

    /**
     * Scans backwards over the latest 1s candles for:
     *   [3-4s flat base] -> [1-2s sudden spike] -> [2-3s tight hold]
     */
    private fun detectBaseSpikeHold(candles: List<Candle1s>, cfg: Config): SequenceResult {
        if (candles.size < cfg.minBaseSeconds + 1) {
            return SequenceResult(SequenceStage.IDLE, Side.NONE, 0, 0.0, 0.0, 0, 0.0, 0.0)
        }

        // First check if a spike just finished and is holding right now
        val n = candles.size
        for (holdLen in cfg.maxHoldSeconds downTo 1) {
            if (holdLen >= n - cfg.minBaseSeconds) continue
            val holdStart = n - holdLen
            val holdSlice = candles.subList(holdStart, n)
            val holdHigh = holdSlice.maxOf { it.high }
            val holdLow = holdSlice.minOf { it.low }
            val holdRange = holdHigh - holdLow
            if (holdRange > cfg.maxHoldRangeUsd) continue

            // Try 1s or 2s spike immediately before hold
            for (spikeLen in 1..2) {
                val spikeStart = holdStart - spikeLen
                if (spikeStart < cfg.minBaseSeconds) continue
                val spikeOpen = candles[spikeStart].open
                val spikeClose = candles[holdStart - 1].close
                val spikeMove = spikeClose - spikeOpen
                val absSpike = Math.abs(spikeMove)
                if (absSpike < cfg.minSpikeUsd) continue

                val side = if (spikeMove > 0.0) Side.UP else Side.DOWN
                val holdLastClose = candles[n - 1].close
                val retrace = when (side) {
                    Side.UP -> Math.max(0.0, spikeClose - holdLastClose) / absSpike
                    Side.DOWN -> Math.max(0.0, holdLastClose - spikeClose) / absSpike
                    Side.NONE -> 1.0
                }
                if (retrace > cfg.maxHoldRetraceFraction) continue

                // Inspect flat base before spike (3-5s)
                val baseEnd = spikeStart
                val baseLen = Math.min(cfg.maxBaseSeconds, baseEnd)
                if (baseLen < cfg.minBaseSeconds) continue
                val baseSlice = candles.subList(baseEnd - baseLen, baseEnd)
                val baseHigh = baseSlice.maxOf { it.high }
                val baseLow = baseSlice.minOf { it.low }
                val baseRange = baseHigh - baseLow
                val baseCvdDelta = Math.abs(baseSlice.last().cvdEnd - baseSlice.first().cvdEnd)

                if (baseRange <= cfg.maxBaseRangeUsd && baseCvdDelta <= cfg.maxBaseCvdAbsUsd) {
                    val stage = if (holdLen >= cfg.minHoldSeconds) {
                        SequenceStage.HOLD_CONFIRMED
                    } else {
                        SequenceStage.HOLD_CONFIRMING
                    }
                    return SequenceResult(
                        stage = stage,
                        spikeSide = side,
                        baseSeconds = baseLen,
                        baseRangeUsd = baseRange,
                        spikeUsd = spikeMove,
                        holdSeconds = holdLen,
                        holdRangeUsd = holdRange,
                        holdRetraceFraction = retrace
                    )
                }
            }
        }

        // Check if market is currently building a flat base (no spike yet)
        val tailLen = Math.min(cfg.minBaseSeconds, n)
        val tail = candles.subList(n - tailLen, n)
        val tailRange = tail.maxOf { it.high } - tail.minOf { it.low }
        if (tailRange <= cfg.maxBaseRangeUsd) {
            return SequenceResult(SequenceStage.BASE_BUILDING, Side.NONE, tailLen, tailRange, 0.0, 0, 0.0, 0.0)
        }

        // Check if latest candle itself is spiking right now
        val last = candles.last()
        val lastMove = last.close - last.open
        if (Math.abs(lastMove) >= cfg.minSpikeUsd) {
            val side = if (lastMove > 0.0) Side.UP else Side.DOWN
            return SequenceResult(SequenceStage.SPIKE_DETECTED, side, 0, 0.0, lastMove, 0, 0.0, 0.0)
        }

        return SequenceResult(SequenceStage.IDLE, Side.NONE, 0, 0.0, 0.0, 0, 0.0, 0.0)
    }

    /**
     * Dynamic Opposite Print Rule:
     * Never blindly skips or blindly continues on a large counter print.
     * Decides using print age-out + tape velocity (raw & screenshot scroll speed) + CVD alignment.
     */
    private fun evaluateOppositePrintRule(
        spikeSide: Side,
        flow: OrderFlowSnapshot,
        vis: VisualSnapshot,
        cfg: Config,
        nowMs: Long
    ): String {
        if (spikeSide == Side.NONE) return "NO_ACTIVE_SIDE"

        val oppUsd = if (spikeSide == Side.UP) flow.lastLargeSellUsd else flow.lastLargeBuyUsd
        val oppTimeMs = if (spikeSide == Side.UP) flow.lastLargeSellEpochMs else flow.lastLargeBuyEpochMs
        if (oppUsd < cfg.notableOppositePrintUsd || oppTimeMs <= 0L) {
            return "NO_OPPOSITE_PRINT"
        }

        val ageMs = Math.max(0L, nowMs - oppTimeMs)
        if (ageMs >= cfg.printAgeOutMs) {
            return "OPPOSITE_PRINT_AGED_OUT"
        }

        val fastTape = vis.tapeScrollSpeedNorm >= cfg.fastTapeNormThreshold ||
            flow.recentTapeUsdPerSec >= cfg.fastTapeUsdPerSecThreshold
        val cvdStillAligned = if (spikeSide == Side.UP) flow.cvdDelta1s >= 0.0 else flow.cvdDelta1s <= 0.0
        val visualBiasAligned = !vis.available ||
            (spikeSide == Side.UP && vis.tapeColorBias >= 0.1) ||
            (spikeSide == Side.DOWN && vis.tapeColorBias <= -0.1)

        return when {
            fastTape && cvdStillAligned && visualBiasAligned -> "FAST_TAPE_CONTINUE"
            fastTape && !cvdStillAligned -> "OPPOSITE_TAPE_REVERSAL"
            !cvdStillAligned -> "OPPOSITE_TAPE_REVERSAL"
            else -> "AMBIGUOUS_COUNTER_PRINT"
        }
    }

    private fun isMacroUnusualDayLocked(mtf: MultiTimeframeSnapshot?, cfg: Config): Boolean {
        if (mtf == null) return false
        return Math.abs(mtf.twentyFourHourMoveUsd) >= cfg.unusual24hMoveUsd ||
            mtf.fifteenMinRangeUsd >= cfg.unusual15mRangeUsd ||
            mtf.currentOrderRateRatio >= cfg.unusualOrderRateRatio
    }

    private fun computeMausamLocked(
        nowMs: Long,
        macroGuardActive: Boolean,
        flow: OrderFlowSnapshot?,
        cfg: Config
    ): Mausam {
        // 1. Live macro / news calendar STORM takes priority
        if (macroGuardActive) return Mausam.STORM
        for (ev in newsEvents) {
            if (nowMs in ev.startMs..ev.endMs && ev.severity == Mausam.STORM) {
                return Mausam.STORM
            }
        }
        if (flow != null && flow.feedLatencyMs > cfg.maxFeedLatencyMs * 2) {
            return Mausam.STORM
        }

        // 2. Check news calendar DRIFT windows
        for (ev in newsEvents) {
            if (nowMs in ev.startMs..ev.endMs && ev.severity == Mausam.DRIFT) {
                return Mausam.DRIFT
            }
        }

        // 3. IST Clock & weekend schedule tagging
        val cal = Calendar.getInstance(istTz)
        cal.timeInMillis = nowMs
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val hm = hour * 100 + minute

        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) {
            return Mausam.THIN
        }
        // US open / major session transition drift window (approx 19:00 - 21:30 IST)
        if (hm in 1900..2130) {
            return Mausam.DRIFT
        }
        // Asian/late-night thin window (approx 02:30 - 06:30 IST)
        if (hm in 230..630) {
            return Mausam.THIN
        }

        return Mausam.CLEAR
    }

    /**
     * Exact parimutuel multiplier slippage after a single max bet hits the target side.
     * Matches Predik 10s pool mechanics verified from live screenshot (e.g. INR 3,092.82 pool).
     */
    private fun calculateProjectedMultiplier(
        poolInr: Double,
        targetMult: Double,
        oppMult: Double,
        betInr: Double
    ): Double {
        if (poolInr <= 0.0 || targetMult <= 1.0 || oppMult <= 1.0) return 0.0
        val pRaw = 1.0 / targetMult
        val qRaw = 1.0 / oppMult
        val sum = pRaw + qRaw
        if (sum <= 0.0) return 0.0
        val payoutRatio = 1.0 / sum
        val targetStake = poolInr * (pRaw / sum)
        val newPool = poolInr + Math.max(0.0, betInr)
        val newTargetStake = targetStake + Math.max(0.0, betInr)
        return if (newTargetStake > 0.0) (newPool * payoutRatio) / newTargetStake else 0.0
    }

    private fun buildEarlyDecision(
        roundId: String,
        action: Action,
        side: Side,
        locked: Boolean,
        finalFlag: Boolean,
        mausam: Mausam,
        macroGuardActive: Boolean,
        stage: SequenceStage,
        primaryReason: String,
        reasonCodes: List<String>,
        remainingMs: Long,
        lockEpochMs: Long,
        refPrice: Double,
        nowMs: Long
    ): Decision {
        return Decision(
            roundId = roundId,
            action = action,
            side = side,
            locked = locked,
            isFinalAtTrigger = finalFlag,
            mausam = mausam,
            macroGuardActive = macroGuardActive,
            sequenceStage = stage,
            confidence = 0.0,
            primaryReason = primaryReason,
            reasonCodes = reasonCodes,
            oneMinMoveUsd = 0.0,
            oneMinSide = Side.NONE,
            spikeUsd = 0.0,
            spikeSide = Side.NONE,
            baseSeconds = 0,
            holdSeconds = 0,
            projectedMultAfterMaxBet = 0.0,
            breakEvenWinRatePct = 0.0,
            liqFuelAligned = false,
            oppositePrintRuleState = "N/A",
            remainingToLockMs = remainingMs,
            lockEpochMs = lockEpochMs,
            referencePrice = refPrice,
            timestampMs = nowMs,
            featureVector = JSONObject()
        )
    }

    private fun buildScoreboardJsonLocked(): JSONObject {
        val byMausam = JSONObject()
        for (m in Mausam.values()) {
            byMausam.put(m.name, (buckets[m] ?: BucketStats()).toJson())
        }
        val recent = JSONArray()
        for (item in settledHistory) recent.put(item)
        return JSONObject().apply {
            put("overall", overallStats.toJson())
            put("byMausam", byMausam)
            put("recentCount", settledHistory.size)
            put("recent", recent)
        }
    }

    private fun loadNewsCalendarLocked(): Int {
        newsEvents.clear()
        val f = File(appContext.filesDir, NEWS_CALENDAR_FILE)
        if (!f.exists() || !f.canRead()) return 0
        return try {
            val raw = f.readText().trim()
            val arr = if (raw.startsWith("[")) JSONArray(raw) else JSONObject(raw).optJSONArray("events") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "EVENT")
                val startMs = obj.optLong("startMs", 0L)
                val endMs = obj.optLong("endMs", 0L)
                if (startMs <= 0L || endMs < startMs) continue
                val sevStr = obj.optString("severity", "STORM").uppercase()
                val sev = when (sevStr) {
                    "DRIFT" -> Mausam.DRIFT
                    "THIN" -> Mausam.THIN
                    else -> Mausam.STORM
                }
                newsEvents.add(NewsEvent(name, startMs, endMs, sev))
            }
            newsEvents.size
        } catch (_: Throwable) {
            0
        }
    }

    private fun loadLedgerLocked() {
        val f = File(appContext.filesDir, LEDGER_FILE)
        if (!f.exists() || !f.canRead()) return
        try {
            val root = JSONObject(f.readText())
            root.optJSONObject("overall")?.let { readBucketInto(it, overallStats) }
            val byM = root.optJSONObject("byMausam")
            if (byM != null) {
                for (m in Mausam.values()) {
                    val obj = byM.optJSONObject(m.name) ?: continue
                    val target = buckets[m] ?: BucketStats().also { buckets[m] = it }
                    readBucketInto(obj, target)
                }
            }
            val recent = root.optJSONArray("recent")
            if (recent != null) {
                for (i in 0 until recent.length()) {
                    val item = recent.optJSONObject(i) ?: continue
                    settledHistory.addLast(item)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun readBucketInto(obj: JSONObject, target: BucketStats) {
        target.wins = obj.optInt("wins", 0)
        target.losses = obj.optInt("losses", 0)
        target.skips = obj.optInt("skips", 0)
        target.pushes = obj.optInt("pushes", 0)
        target.stableHoldWins = obj.optInt("stableHoldWins", 0)
        target.stableHoldLosses = obj.optInt("stableHoldLosses", 0)
        target.totalExecutedPnlUnits = obj.optDouble("pnlUnits", 0.0)
    }

    private fun saveLedgerLocked() {
        try {
            val target = File(appContext.filesDir, LEDGER_FILE)
            val tmp = File(appContext.filesDir, "$LEDGER_FILE.tmp")
            val payload = buildScoreboardJsonLocked().toString()
            tmp.writeText(payload)
            if (!tmp.renameTo(target)) {
                target.writeText(payload)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }
}
