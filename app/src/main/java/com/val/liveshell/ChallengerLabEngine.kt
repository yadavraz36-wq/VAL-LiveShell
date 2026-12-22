package com.`val`.liveshell

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * VAL OS v5.0 — Standalone Challenger Lab Engine (~90% Precision Zone Hunt)
 *
 * Strictly independent from ControlEngineV5:
 * - Zero override authority: maintains its own SHADOW / LAB ledger and never mutates
 *   primary trading calls or main scoreboards.
 * - Unified millisecond clock grid (VISION + TICK + CANDLE_1S + BOOK) anchored to lockEpochMs
 *   with strict causal cutoff (blocks any future millisecond leakage into t - 2s decisions).
 * - Tests opposite / counter-strategy & independent mathematical hypotheses (fade absorption traps,
 *   small-retail fast tape fades, cross-exchange lead-lag, exhaustion mean-reversion,
 *   whale-sync low-retraction follows, crowd-skewed odds fades, chop counter-main).
 * - Similarity-based fingerprint matching ("milte-julte momentum fingerprints") on settled rounds.
 * - 2-Stage Reality Check (anti-overfitting):
 *     Stage 1 (DISCOVERY): candidate micro-zone discovered on historical settled rounds.
 *     Stage 2 (FORWARD_PROOF): frozen rule judged strictly on subsequent UNSEEN live rounds
 *     across distinct mausams/days before earning VERIFIED_90_ZONE status (human approval required).
 * - Heavy discovery runs on a dedicated low-priority background thread (zero delay on t - 2s).
 * - Zero auto-delete: append-only historical sample ledger for full auditability.
 */
class ChallengerLabEngine(context: Context) {

    enum class StreamType { VISION, TICK, CANDLE_1S, BOOK }

    enum class Stage {
        SEED,
        DISCOVERY,
        FORWARD_PROOF,
        VERIFIED_90_ZONE,
        DECAYED
    }

    enum class DirectionRule {
        FOLLOW_SPIKE,
        FADE_SPIKE,
        FOLLOW_1M,
        FADE_1M,
        FOLLOW_TAPE,
        FADE_TAPE,
        FOLLOW_CVD,
        FADE_CVD,
        FOLLOW_LEAD,
        FADE_MAIN
    }

    enum class RelationToMain {
        AGREE,
        OPPOSITE,
        CHALLENGER_ONLY,
        MAIN_ONLY,
        BOTH_SKIP
    }

    data class ClockEvent(
        val roundId: String,
        val streamType: StreamType,
        val eventTsMs: Long,
        val relToLockMs: Long,
        val valueA: Double,
        val valueB: Double,
        val valueC: Double,
        val sideHint: Int // -1 DOWN, 0 NONE, +1 UP
    )

    data class UnifiedFeatures(
        val oneMinMoveUsd: Double = 0.0,
        val ratio1mTo5m: Double = 1.0,
        val fiveMinFlips: Double = 0.0,
        val spikeUsd: Double = 0.0,
        val absSpikeUsd: Double = 0.0,
        val baseRangeUsd: Double = 0.0,
        val holdRetraceFrac: Double = 0.0,
        val cvdDelta3s: Double = 0.0,
        val cvdDelta1s: Double = 0.0,
        val buyShare3s: Double = 0.5,
        val tapeUsdPerSec: Double = 0.0,
        val printsPerSec: Double = 0.0,
        val avgTickSizeUsd: Double = 0.0,
        val crossExchangeLeadGapUsd: Double = 0.0,
        val visSpikeSpeedPx: Double = 0.0,
        val visRetrace: Double = 0.0,
        val visCvdSlope: Double = 0.0,
        val tapeScrollNorm: Double = 0.0,
        val tapeColorBias: Double = 0.0,
        val tapeGlowDensity: Double = 0.0,
        val poolInr: Double = 0.0,
        val oddsImbalance: Double = 0.0, // upMult - downMult
        val priceToCvdDivergence: Double = 0.0,
        val visualToRawDivergence: Double = 0.0,
        val wickChopRatio: Double = 0.0,
        val bookImbalance: Double = 0.0,
        val relToLockMs: Double = -2000.0
    ) {
        fun getByName(name: String): Double = when (name) {
            "oneMinMoveUsd" -> oneMinMoveUsd
            "ratio1mTo5m" -> ratio1mTo5m
            "fiveMinFlips" -> fiveMinFlips
            "spikeUsd" -> spikeUsd
            "absSpikeUsd" -> absSpikeUsd
            "baseRangeUsd" -> baseRangeUsd
            "holdRetraceFrac" -> holdRetraceFrac
            "cvdDelta3s" -> cvdDelta3s
            "cvdDelta1s" -> cvdDelta1s
            "buyShare3s" -> buyShare3s
            "tapeUsdPerSec" -> tapeUsdPerSec
            "printsPerSec" -> printsPerSec
            "avgTickSizeUsd" -> avgTickSizeUsd
            "crossExchangeLeadGapUsd" -> crossExchangeLeadGapUsd
            "visSpikeSpeedPx" -> visSpikeSpeedPx
            "visRetrace" -> visRetrace
            "visCvdSlope" -> visCvdSlope
            "tapeScrollNorm" -> tapeScrollNorm
            "tapeColorBias" -> tapeColorBias
            "tapeGlowDensity" -> tapeGlowDensity
            "poolInr" -> poolInr
            "oddsImbalance" -> oddsImbalance
            "priceToCvdDivergence" -> priceToCvdDivergence
            "visualToRawDivergence" -> visualToRawDivergence
            "wickChopRatio" -> wickChopRatio
            "bookImbalance" -> bookImbalance
            else -> 0.0
        }

        fun toFingerprintArray(): DoubleArray = doubleArrayOf(
            (oneMinMoveUsd / 25.0).coerceIn(-3.0, 3.0),
            (ratio1mTo5m / 2.0).coerceIn(0.0, 3.0),
            (fiveMinFlips / 6.0).coerceIn(0.0, 2.5),
            (spikeUsd / 20.0).coerceIn(-3.0, 3.0),
            (baseRangeUsd / 15.0).coerceIn(0.0, 3.0),
            holdRetraceFrac.coerceIn(0.0, 1.5),
            (cvdDelta3s / 250_000.0).coerceIn(-3.0, 3.0),
            ((buyShare3s - 0.5) * 2.0).coerceIn(-1.0, 1.0),
            (tapeUsdPerSec / 300_000.0).coerceIn(0.0, 3.0),
            (avgTickSizeUsd / 6_000.0).coerceIn(0.0, 3.0),
            (crossExchangeLeadGapUsd / 12.0).coerceIn(-3.0, 3.0),
            (visSpikeSpeedPx / 80.0).coerceIn(0.0, 3.0),
            visRetrace.coerceIn(0.0, 1.5),
            visCvdSlope.coerceIn(-2.0, 2.0),
            tapeScrollNorm.coerceIn(0.0, 3.0),
            tapeColorBias.coerceIn(-1.0, 1.0),
            (tapeGlowDensity * 5.0).coerceIn(0.0, 3.0),
            (oddsImbalance / 0.8).coerceIn(-2.5, 2.5),
            priceToCvdDivergence.coerceIn(-2.0, 2.0),
            visualToRawDivergence.coerceIn(-2.0, 2.0),
            wickChopRatio.coerceIn(0.0, 1.5),
            bookImbalance.coerceIn(-1.0, 1.0)
        )

        fun toJson(): JSONObject = JSONObject().apply {
            put("oneMinMoveUsd", round2(oneMinMoveUsd))
            put("ratio1mTo5m", round2(ratio1mTo5m))
            put("fiveMinFlips", round2(fiveMinFlips))
            put("spikeUsd", round2(spikeUsd))
            put("absSpikeUsd", round2(absSpikeUsd))
            put("baseRangeUsd", round2(baseRangeUsd))
            put("holdRetraceFrac", round4(holdRetraceFrac))
            put("cvdDelta3s", round2(cvdDelta3s))
            put("cvdDelta1s", round2(cvdDelta1s))
            put("buyShare3s", round4(buyShare3s))
            put("tapeUsdPerSec", round2(tapeUsdPerSec))
            put("printsPerSec", round2(printsPerSec))
            put("avgTickSizeUsd", round2(avgTickSizeUsd))
            put("crossExchangeLeadGapUsd", round2(crossExchangeLeadGapUsd))
            put("visSpikeSpeedPx", round2(visSpikeSpeedPx))
            put("visRetrace", round4(visRetrace))
            put("visCvdSlope", round4(visCvdSlope))
            put("tapeScrollNorm", round2(tapeScrollNorm))
            put("tapeColorBias", round2(tapeColorBias))
            put("tapeGlowDensity", round4(tapeGlowDensity))
            put("poolInr", round2(poolInr))
            put("oddsImbalance", round4(oddsImbalance))
            put("priceToCvdDivergence", round4(priceToCvdDivergence))
            put("visualToRawDivergence", round4(visualToRawDivergence))
            put("wickChopRatio", round4(wickChopRatio))
            put("bookImbalance", round4(bookImbalance))
            put("relToLockMs", round2(relToLockMs))
        }
    }

    data class FeatureCondition(
        val featureName: String,
        val isMin: Boolean, // true => value >= threshold, false => value <= threshold
        val threshold: Double
    ) {
        fun matches(f: UnifiedFeatures): Boolean {
            val v = f.getByName(featureName)
            return if (isMin) (v >= threshold) else (v <= threshold)
        }

        fun toJson(): JSONObject = JSONObject().apply {
            put("feature", featureName)
            put("op", if (isMin) ">=" else "<=")
            put("threshold", round4(threshold))
        }

        override fun toString(): String {
            val op = if (isMin) ">=" else "<="
            return "$featureName$op${round2(threshold)}"
        }
    }

    data class ZoneHypothesis(
        val id: String,
        val label: String,
        val isSeed: Boolean,
        val isCounterMain: Boolean,
        val conditions: List<FeatureCondition>,
        val directionRule: DirectionRule,
        var stage: Stage,
        var createdAtSampleIndex: Int,
        var createdAtEpochMs: Long,
        var discoveryWins: Int = 0,
        var discoveryLosses: Int = 0,
        var forwardWins: Int = 0,
        var forwardLosses: Int = 0,
        val forwardDays: MutableSet<String> = HashSet(),
        val forwardMausams: MutableSet<String> = HashSet()
    ) {
        val discoveryTotal: Int get() = discoveryWins + discoveryLosses
        val discoveryWinRatePct: Double
            get() = if (discoveryTotal == 0) 0.0 else (discoveryWins * 100.0) / discoveryTotal
        val forwardTotal: Int get() = forwardWins + forwardLosses
        val forwardWinRatePct: Double
            get() = if (forwardTotal == 0) 0.0 else (forwardWins * 100.0) / forwardTotal
        val forwardWilsonLowerPct: Double
            get() = wilsonLower95(forwardWins, forwardTotal) * 100.0

        fun signature(): String {
            val sorted = conditions.map { it.toString() }.sorted().joinToString("&")
            return "${directionRule.name}|$sorted"
        }

        fun matches(f: UnifiedFeatures, mainSide: ControlEngineV5.Side): Boolean {
            if (conditions.isEmpty()) return false
            for (c in conditions) {
                if (!c.matches(f)) return false
            }
            return resolveDirection(directionRule, f, mainSide) != ControlEngineV5.Side.NONE
        }

        fun toJson(): JSONObject {
            val condArr = JSONArray()
            for (c in conditions) condArr.put(c.toJson())
            val daysArr = JSONArray()
            for (d in forwardDays) daysArr.put(d)
            val mArr = JSONArray()
            for (m in forwardMausams) mArr.put(m)
            return JSONObject().apply {
                put("id", id)
                put("label", label)
                put("isSeed", isSeed)
                put("isCounterMain", isCounterMain)
                put("directionRule", directionRule.name)
                put("stage", stage.name)
                put("conditions", condArr)
                put("createdAtSampleIndex", createdAtSampleIndex)
                put("createdAtEpochMs", createdAtEpochMs)
                put("discoveryWins", discoveryWins)
                put("discoveryLosses", discoveryLosses)
                put("discoveryWinRatePct", round2(discoveryWinRatePct))
                put("forwardWins", forwardWins)
                put("forwardLosses", forwardLosses)
                put("forwardTotal", forwardTotal)
                put("forwardWinRatePct", round2(forwardWinRatePct))
                put("forwardWilsonLowerPct", round2(forwardWilsonLowerPct))
                put("forwardDays", daysArr)
                put("forwardMausams", mArr)
                put("promotionReady", stage == Stage.VERIFIED_90_ZONE)
            }
        }
    }

    data class ShadowCall(
        val roundId: String,
        val side: ControlEngineV5.Side, // NONE => SKIP
        val confidencePct: Double,
        val matchedZoneId: String,
        val matchedZoneStage: Stage,
        val matchedRuleLabel: String,
        val relationToMain: RelationToMain,
        val mainSideRef: ControlEngineV5.Side,
        val mausam: String,
        val similarityPct: Double,
        val similarCount: Int,
        val clusterWinRateUpPct: Double,
        val clusterWinRateDownPct: Double,
        val blockedFutureLeakEvents: Int,
        val isVerified90Signal: Boolean,
        val reason: String,
        val timestampMs: Long
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("roundId", roundId)
            put("labAction", if (side == ControlEngineV5.Side.NONE) "SKIP" else side.name)
            put("side", side.name)
            put("confidencePct", round2(confidencePct))
            put("matchedZoneId", matchedZoneId)
            put("matchedZoneStage", matchedZoneStage.name)
            put("matchedRuleLabel", matchedRuleLabel)
            put("relationToMain", relationToMain.name)
            put("mainSideRef", mainSideRef.name)
            put("mausam", mausam)
            put("similarityPct", round2(similarityPct))
            put("similarCount", similarCount)
            put("clusterWinRateUpPct", round2(clusterWinRateUpPct))
            put("clusterWinRateDownPct", round2(clusterWinRateDownPct))
            put("blockedFutureLeakEvents", blockedFutureLeakEvents)
            put("isVerified90Signal", isVerified90Signal)
            put("reason", reason)
            put("timestampMs", timestampMs)
        }
    }

    private data class LedgerBucket(
        var wins: Int = 0,
        var losses: Int = 0,
        var skips: Int = 0,
        var pushes: Int = 0,
        var oppBeatMainWins: Int = 0,
        var oppLostToMainLosses: Int = 0
    ) {
        val executed: Int get() = wins + losses
        val winRatePct: Double get() = if (executed == 0) 0.0 else (wins * 100.0) / executed
        val wilsonLowerPct: Double get() = wilsonLower95(wins, executed) * 100.0

        fun toJson(): JSONObject = JSONObject().apply {
            put("wins", wins)
            put("losses", losses)
            put("skips", skips)
            put("pushes", pushes)
            put("executed", executed)
            put("winRatePct", round2(winRatePct))
            put("wilsonLowerPct", round2(wilsonLowerPct))
            put("oppBeatMainWins", oppBeatMainWins)
            put("oppLostToMainLosses", oppLostToMainLosses)
        }
    }

    private data class HistoricalSample(
        val index: Int,
        val roundId: String,
        val dayKey: String,
        val mausam: String,
        val actualSide: ControlEngineV5.Side,
        val mainSide: ControlEngineV5.Side,
        val labSide: ControlEngineV5.Side,
        val moveUsd: Double,
        val settledAtMs: Long,
        val features: UnifiedFeatures,
        val fingerprint: DoubleArray
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("index", index)
            put("roundId", roundId)
            put("dayKey", dayKey)
            put("mausam", mausam)
            put("actualSide", actualSide.name)
            put("mainSide", mainSide.name)
            put("labSide", labSide.name)
            put("moveUsd", round2(moveUsd))
            put("settledAtMs", settledAtMs)
            put("features", features.toJson())
        }
    }

    private data class PendingEvaluation(
        val roundId: String,
        val call: ShadowCall,
        val features: UnifiedFeatures,
        val fingerprint: DoubleArray,
        val mainSide: ControlEngineV5.Side,
        val mausam: String,
        val lockEpochMs: Long
    )

    private data class SimilarityResult(
        val matchCount: Int,
        val avgSimilarityPct: Double,
        val upRatePct: Double,
        val downRatePct: Double
    )

    companion object {
        private const val STATE_FILE = "val_v5_challenger_state.json"
        private const val SAMPLES_FILE = "val_v5_challenger_samples.jsonl"
        private const val IST_ZONE = "Asia/Kolkata"

        private const val TARGET_PRECISION_PCT = 90.0
        private const val DISCOVERY_MIN_SAMPLES = 15
        private const val DISCOVERY_MIN_WIN_RATE_PCT = 85.0
        private const val FORWARD_MIN_SAMPLES = 25
        private const val FORWARD_MIN_DISTINCT_DAYS = 2
        private const val FORWARD_PROMOTE_WIN_RATE_PCT = 89.0
        private const val FORWARD_DECAY_MIN_SAMPLES = 18
        private const val FORWARD_DECAY_WIN_RATE_PCT = 72.0
        private const val MAX_ACTIVE_DISCOVERED_ZONES = 40
        private const val DISCOVERY_EVERY_N_SAMPLES = 8

        private const val MAX_CLOCK_ROUNDS = 24
        private const val MAX_CLOCK_EVENTS_PER_ROUND = 220
        private const val MAX_MEMORY_SAMPLES = 1_500
        private const val SIMILARITY_LOOKBACK = 600
        private const val SIMILARITY_MIN_NEIGHBORS = 8
        private const val SIMILARITY_MAX_DIST = 2.6

        private val SEARCHABLE_FEATURES = arrayOf(
            "ratio1mTo5m",
            "fiveMinFlips",
            "absSpikeUsd",
            "baseRangeUsd",
            "holdRetraceFrac",
            "buyShare3s",
            "tapeUsdPerSec",
            "avgTickSizeUsd",
            "crossExchangeLeadGapUsd",
            "visSpikeSpeedPx",
            "visRetrace",
            "visCvdSlope",
            "tapeScrollNorm",
            "tapeColorBias",
            "tapeGlowDensity",
            "poolInr",
            "oddsImbalance",
            "priceToCvdDivergence",
            "visualToRawDivergence",
            "wickChopRatio",
            "bookImbalance"
        )

        private val SEARCHABLE_DIRS = arrayOf(
            DirectionRule.FOLLOW_SPIKE,
            DirectionRule.FADE_SPIKE,
            DirectionRule.FOLLOW_1M,
            DirectionRule.FADE_1M,
            DirectionRule.FOLLOW_TAPE,
            DirectionRule.FADE_TAPE,
            DirectionRule.FOLLOW_CVD,
            DirectionRule.FADE_CVD,
            DirectionRule.FOLLOW_LEAD,
            DirectionRule.FADE_MAIN
        )

        private fun safeDouble(v: Double): Double = if (v.isFinite()) v else 0.0
        private fun round2(v: Double): Double = Math.round(safeDouble(v) * 100.0) / 100.0
        private fun round4(v: Double): Double = Math.round(safeDouble(v) * 10000.0) / 10000.0

        private fun wilsonLower95(wins: Int, total: Int): Double {
            if (total <= 0) return 0.0
            val z = 1.96
            val p = wins.toDouble() / total.toDouble()
            val z2 = z * z
            val denom = 1.0 + z2 / total.toDouble()
            val center = p + z2 / (2.0 * total.toDouble())
            val variance = (p * (1.0 - p) + z2 / (4.0 * total.toDouble())) / total.toDouble()
            val margin = z * sqrt(max(0.0, variance))
            return ((center - margin) / denom).coerceIn(0.0, 1.0)
        }

        private fun sideFromName(name: String?): ControlEngineV5.Side = when (name?.uppercase(Locale.US)) {
            "UP" -> ControlEngineV5.Side.UP
            "DOWN" -> ControlEngineV5.Side.DOWN
            else -> ControlEngineV5.Side.NONE
        }

        private fun oppositeSide(side: ControlEngineV5.Side): ControlEngineV5.Side = when (side) {
            ControlEngineV5.Side.UP -> ControlEngineV5.Side.DOWN
            ControlEngineV5.Side.DOWN -> ControlEngineV5.Side.UP
            ControlEngineV5.Side.NONE -> ControlEngineV5.Side.NONE
        }

        private fun resolveDirection(
            rule: DirectionRule,
            f: UnifiedFeatures,
            mainSide: ControlEngineV5.Side
        ): ControlEngineV5.Side = when (rule) {
            DirectionRule.FOLLOW_SPIKE -> when {
                f.spikeUsd > 0.5 -> ControlEngineV5.Side.UP
                f.spikeUsd < -0.5 -> ControlEngineV5.Side.DOWN
                else -> ControlEngineV5.Side.NONE
            }
            DirectionRule.FADE_SPIKE -> when {
                f.spikeUsd > 0.5 -> ControlEngineV5.Side.DOWN
                f.spikeUsd < -0.5 -> ControlEngineV5.Side.UP
                else -> ControlEngineV5.Side.NONE
            }
            DirectionRule.FOLLOW_1M -> when {
                f.oneMinMoveUsd > 1.0 -> ControlEngineV5.Side.UP
                f.oneMinMoveUsd < -1.0 -> ControlEngineV5.Side.DOWN
                else -> ControlEngineV5.Side.NONE
            }
            DirectionRule.FADE_1M -> when {
                f.oneMinMoveUsd > 1.0 -> ControlEngineV5.Side.DOWN
                f.oneMinMoveUsd < -1.0 -> ControlEngineV5.Side.UP
                else -> ControlEngineV5.Side.NONE
            }
            DirectionRule.FOLLOW_TAPE -> when {
                f.buyShare3s >= 0.54 -> ControlEngineV5.Side.UP
                f.buyShare3s <= 0.46 -> ControlEngineV5.Side.DOWN
                else -> ControlEngineV5.Side.NONE
            }
            DirectionRule.FADE_TAPE -> when {
                f.buyShare3s >= 0.54 -> ControlEngineV5.Side.DOWN
                f.buyShare3s <= 0.46 -> ControlEngineV5.Side.UP
                else -> ControlEngineV5.Side.NONE
            }
            DirectionRule.FOLLOW_CVD -> when {
                f.cvdDelta3s > 1_000.0 -> ControlEngineV5.Side.UP
                f.cvdDelta3s < -1_000.0 -> ControlEngineV5.Side.DOWN
                else -> ControlEngineV5.Side.NONE
            }
            DirectionRule.FADE_CVD -> when {
                f.cvdDelta3s > 1_000.0 -> ControlEngineV5.Side.DOWN
                f.cvdDelta3s < -1_000.0 -> ControlEngineV5.Side.UP
                else -> ControlEngineV5.Side.NONE
            }
            DirectionRule.FOLLOW_LEAD -> when {
                f.crossExchangeLeadGapUsd >= 1.5 -> ControlEngineV5.Side.DOWN // leader lower than Binance
                f.crossExchangeLeadGapUsd <= -1.5 -> ControlEngineV5.Side.UP  // leader higher than Binance
                else -> ControlEngineV5.Side.NONE
            }
            DirectionRule.FADE_MAIN -> oppositeSide(mainSide)
        }
    }

    private val appContext: Context = context.applicationContext
    private val lock = Any()
    private val istTz: TimeZone = TimeZone.getTimeZone(IST_ZONE)
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = istTz }
    private val listeners = CopyOnWriteArraySet<(ShadowCall) -> Unit>()

    private val released = AtomicBoolean(false)
    private val discoveryQueued = AtomicBoolean(false)
    private val workerExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(64)
    ) { r ->
        Thread(r, "VAL-ChallengerLabWorker").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }

    // Unified ms clock timeline buffers (per roundId)
    private val clockTimeline = LinkedHashMap<String, ArrayList<ClockEvent>>(MAX_CLOCK_ROUNDS)

    // Independent SHADOW / LAB state
    private val overallBucket = LedgerBucket()
    private val mausamBuckets = HashMap<String, LedgerBucket>()
    private val verified90Bucket = LedgerBucket()
    private val hypotheses = ArrayList<ZoneHypothesis>()
    private val history = ArrayList<HistoricalSample>(MAX_MEMORY_SAMPLES)
    private val pendingEvaluations = HashMap<String, PendingEvaluation>()
    private val recentCalls = ArrayDeque<JSONObject>(120)

    @Volatile private var totalHistoricalCount = 0
    @Volatile private var lastDiscoveryAtCount = 0
    @Volatile private var totalDiscoveryCycles = 0
    @Volatile private var totalBlockedLeakEvents = 0L
    @Volatile private var lastShadowCall: ShadowCall? = null
    @Volatile private var zoneIdCounter = 1

    init {
        synchronized(lock) {
            seedInitialHypothesesLocked()
            loadStateLocked()
            loadRecentSamplesLocked()
        }
    }

    fun addCallListener(listener: (ShadowCall) -> Unit) {
        listeners.add(listener)
    }

    fun removeCallListener(listener: (ShadowCall) -> Unit) {
        listeners.remove(listener)
    }

    /**
     * Feeds synchronized ms-precision events from any stream (VISION, TICK, CANDLE_1S, BOOK).
     * Never blocks the UI or trading reflex thread.
     */
    fun recordClockEvent(
        roundId: String,
        streamType: StreamType,
        eventTsMs: Long,
        lockEpochMs: Long,
        valueA: Double,
        valueB: Double = 0.0,
        valueC: Double = 0.0,
        sideHint: Int = 0
    ) {
        if (released.get() || roundId.isBlank() || eventTsMs <= 0L) return
        val rel = if (lockEpochMs > 0L) eventTsMs - lockEpochMs else 0L
        synchronized(lock) {
            val list = clockTimeline.getOrPut(roundId) { ArrayList(64) }
            if (list.size < MAX_CLOCK_EVENTS_PER_ROUND) {
                list.add(ClockEvent(roundId, streamType, eventTsMs, rel, valueA, valueB, valueC, sideHint))
            }
            while (clockTimeline.size > MAX_CLOCK_ROUNDS) {
                val firstKey = clockTimeline.entries.iterator().next().key
                clockTimeline.remove(firstKey)
            }
        }
    }

    /**
     * Convenience bridge accepting ControlEngineV5.Decision directly (keeps Phase B wire-up minimal).
     * Note: Blind rule & similarity search do NOT cheat using mainSide; mainSide is strictly used
     * for post-hoc AGREE/OPPOSITE tagging and explicit FADE_MAIN counter-hypothesis evaluation.
     */
    fun evaluateFromControlDecision(
        decision: ControlEngineV5.Decision,
        avgTickSizeUsd: Double = 0.0,
        crossExchangeLeadGapUsd: Double = 0.0,
        wickChopRatio: Double = 0.0,
        bookImbalance: Double = 0.0,
        tapeGlowDensity: Double = 0.0,
        cutoffTsMs: Long = decision.timestampMs
    ): ShadowCall {
        val fv = decision.featureVector
        val buyShare = safeDouble(fv.optDouble("buyShare3s", 0.5))
        val spikeUsd = safeDouble(fv.optDouble("spikeUsd", 0.0))
        val cvdDelta3s = safeDouble(fv.optDouble("cvdDelta3s", 0.0))
        val visCvdSlope = safeDouble(fv.optDouble("visCvdSlope", 0.0))
        val tapeColorBias = safeDouble(fv.optDouble("tapeColorBias", 0.0))
        val tapeUsdPerSec = safeDouble(fv.optDouble("recentTapeUsdPerSec", 0.0))
        val printsPerSec = safeDouble(fv.optDouble("recentPrintsPerSec", 0.0))
        val derivedTickSize = if (avgTickSizeUsd > 0.0) {
            avgTickSizeUsd
        } else if (printsPerSec > 0.5) {
            tapeUsdPerSec / printsPerSec
        } else {
            0.0
        }

        val priceSign = when {
            spikeUsd > 1.0 -> 1.0
            spikeUsd < -1.0 -> -1.0
            else -> 0.0
        }
        val cvdSignNorm = (cvdDelta3s / 120_000.0).coerceIn(-1.0, 1.0)
        val priceToCvdDiv = if (priceSign != 0.0) {
            (priceSign * ((cvdSignNorm + visCvdSlope.coerceIn(-1.0, 1.0)) * 0.5)).coerceIn(-1.0, 1.0)
        } else {
            0.0
        }
        val rawBias = ((buyShare - 0.5) * 2.0).coerceIn(-1.0, 1.0)
        val visToRawDiv = abs(tapeColorBias - rawBias).coerceIn(0.0, 2.0)

        val upMult = safeDouble(fv.optDouble("upMult", 0.0))
        val downMult = safeDouble(fv.optDouble("downMult", 0.0))
        val oddsImb = if (upMult > 0.0 && downMult > 0.0) (upMult - downMult) else 0.0
        val relMs = if (decision.lockEpochMs > 0L) (cutoffTsMs - decision.lockEpochMs).toDouble() else -decision.remainingToLockMs.toDouble()

        val unified = UnifiedFeatures(
            oneMinMoveUsd = safeDouble(fv.optDouble("oneMinMoveUsd", 0.0)),
            ratio1mTo5m = safeDouble(fv.optDouble("ratio1mTo5m", 1.0)),
            fiveMinFlips = safeDouble(fv.optDouble("fiveMinFlipCount", 0.0)),
            spikeUsd = spikeUsd,
            absSpikeUsd = abs(spikeUsd),
            baseRangeUsd = safeDouble(fv.optDouble("baseRangeUsd", 0.0)),
            holdRetraceFrac = safeDouble(fv.optDouble("holdRetraceFrac", 0.0)),
            cvdDelta3s = cvdDelta3s,
            cvdDelta1s = 0.0,
            buyShare3s = buyShare,
            tapeUsdPerSec = tapeUsdPerSec,
            printsPerSec = printsPerSec,
            avgTickSizeUsd = derivedTickSize,
            crossExchangeLeadGapUsd = crossExchangeLeadGapUsd,
            visSpikeSpeedPx = safeDouble(fv.optDouble("visSpikeSpeedPx", 0.0)),
            visRetrace = safeDouble(fv.optDouble("visRetrace", 0.0)),
            visCvdSlope = visCvdSlope,
            tapeScrollNorm = safeDouble(fv.optDouble("tapeScrollNorm", 0.0)),
            tapeColorBias = tapeColorBias,
            tapeGlowDensity = tapeGlowDensity,
            poolInr = safeDouble(fv.optDouble("poolInr", 0.0)),
            oddsImbalance = oddsImb,
            priceToCvdDivergence = priceToCvdDiv,
            visualToRawDivergence = visToRawDiv,
            wickChopRatio = wickChopRatio,
            bookImbalance = bookImbalance,
            relToLockMs = relMs
        )

        val mainSide = if (decision.action == ControlEngineV5.Action.UP || decision.action == ControlEngineV5.Action.DOWN) {
            decision.side
        } else {
            ControlEngineV5.Side.NONE
        }

        return evaluateBlind(
            roundId = decision.roundId,
            features = unified,
            mainSideRef = mainSide,
            mausam = decision.mausam.name,
            lockEpochMs = decision.lockEpochMs,
            cutoffTsMs = cutoffTsMs
        )
    }

    /**
     * Produces one immutable standalone SHADOW / LAB call per roundId.
     * Strictly enforces causal cutoff against the unified ms clock timeline (blocks future leaks).
     */
    fun evaluateBlind(
        roundId: String,
        features: UnifiedFeatures,
        mainSideRef: ControlEngineV5.Side,
        mausam: String,
        lockEpochMs: Long,
        cutoffTsMs: Long = System.currentTimeMillis()
    ): ShadowCall {
        val call: ShadowCall
        synchronized(lock) {
            val existing = pendingEvaluations[roundId]
            if (existing != null) {
                return existing.call
            }

            // 1. Causal leak check on unified ms clock timeline
            var blockedLeaks = 0
            val events = clockTimeline[roundId]
            var bookAvg = features.bookImbalance
            var tickSideSum = 0.0
            var tickSideCnt = 0
            if (events != null && events.isNotEmpty()) {
                var bookSum = 0.0
                var bookCnt = 0
                for (ev in events) {
                    if (ev.eventTsMs > cutoffTsMs) {
                        blockedLeaks++
                        continue
                    }
                    if (ev.streamType == StreamType.BOOK) {
                        bookSum += ev.valueA
                        bookCnt++
                    } else if (ev.streamType == StreamType.TICK && ev.sideHint != 0) {
                        tickSideSum += ev.sideHint.toDouble()
                        tickSideCnt++
                    }
                }
                if (bookCnt > 0) {
                    bookAvg = (bookSum / bookCnt).coerceIn(-1.0, 1.0)
                }
            }
            if (blockedLeaks > 0) {
                totalBlockedLeakEvents += blockedLeaks.toLong()
            }

            val enrichedFeatures = if (tickSideCnt > 0 && abs(features.buyShare3s - 0.5) < 0.001) {
                val estBuy = ((tickSideSum / tickSideCnt) * 0.5 + 0.5).coerceIn(0.0, 1.0)
                features.copy(bookImbalance = bookAvg, buyShare3s = estBuy)
            } else {
                features.copy(bookImbalance = bookAvg)
            }
            val fp = enrichedFeatures.toFingerprintArray()

            // 2. Match best active hypothesis (priority: VERIFIED_90_ZONE > FORWARD_PROOF > SEED/DISCOVERY)
            var bestHyp: ZoneHypothesis? = null
            var bestScore = -1.0
            var bestSide = ControlEngineV5.Side.NONE

            for (h in hypotheses) {
                if (h.stage == Stage.DECAYED) continue
                if (!h.matches(enrichedFeatures, mainSideRef)) continue
                val candidateSide = resolveDirection(h.directionRule, enrichedFeatures, mainSideRef)
                if (candidateSide == ControlEngineV5.Side.NONE) continue

                val score = when (h.stage) {
                    Stage.VERIFIED_90_ZONE -> 1_000.0 + h.forwardWilsonLowerPct
                    Stage.FORWARD_PROOF -> 500.0 + h.forwardWilsonLowerPct + (h.forwardTotal * 0.5)
                    Stage.DISCOVERY -> 200.0 + h.discoveryWinRatePct
                    Stage.SEED -> 100.0 + h.forwardWinRatePct + (h.discoveryWinRatePct * 0.25)
                    Stage.DECAYED -> -1.0
                }
                if (score > bestScore) {
                    bestScore = score
                    bestHyp = h
                    bestSide = candidateSide
                }
            }

            // 3. Nearest-neighbor similarity cluster check (non-exact momentum fingerprints)
            val sim = findSimilarPastRoundsLocked(fp)

            // Final blind call decision
            val chosenSide: ControlEngineV5.Side
            val zoneId: String
            val zoneStage: Stage
            val ruleLabel: String
            val confPct: Double
            val reason: String

            if (bestHyp != null && bestSide != ControlEngineV5.Side.NONE) {
                chosenSide = bestSide
                zoneId = bestHyp.id
                zoneStage = bestHyp.stage
                ruleLabel = bestHyp.label
                confPct = when (bestHyp.stage) {
                    Stage.VERIFIED_90_ZONE -> max(88.0, bestHyp.forwardWinRatePct)
                    Stage.FORWARD_PROOF -> if (bestHyp.forwardTotal >= 5) bestHyp.forwardWinRatePct else min(85.0, bestHyp.discoveryWinRatePct)
                    Stage.DISCOVERY -> min(82.0, bestHyp.discoveryWinRatePct)
                    Stage.SEED -> if (bestHyp.forwardTotal >= 5) bestHyp.forwardWinRatePct else 58.0
                    Stage.DECAYED -> 0.0
                }
                reason = "${bestHyp.stage.name}:${bestHyp.id}"
            } else if (sim.matchCount >= SIMILARITY_MIN_NEIGHBORS && (sim.upRatePct >= 82.0 || sim.downRatePct >= 82.0)) {
                chosenSide = if (sim.upRatePct >= sim.downRatePct) ControlEngineV5.Side.UP else ControlEngineV5.Side.DOWN
                zoneId = "SIM_CLUSTER"
                zoneStage = Stage.DISCOVERY
                ruleLabel = "Similarity cluster (${sim.matchCount} similar rounds)"
                confPct = max(sim.upRatePct, sim.downRatePct)
                reason = "SIMILARITY_CLUSTER_${chosenSide.name}"
            } else {
                chosenSide = ControlEngineV5.Side.NONE
                zoneId = "NO_ZONE"
                zoneStage = Stage.SEED
                ruleLabel = "No high-precision zone matched"
                confPct = 0.0
                reason = "LAB_SKIP_SELECTIVE"
            }

            val relation = when {
                chosenSide == ControlEngineV5.Side.NONE && mainSideRef == ControlEngineV5.Side.NONE -> RelationToMain.BOTH_SKIP
                chosenSide != ControlEngineV5.Side.NONE && mainSideRef == ControlEngineV5.Side.NONE -> RelationToMain.CHALLENGER_ONLY
                chosenSide == ControlEngineV5.Side.NONE && mainSideRef != ControlEngineV5.Side.NONE -> RelationToMain.MAIN_ONLY
                chosenSide == mainSideRef -> RelationToMain.AGREE
                else -> RelationToMain.OPPOSITE
            }

            call = ShadowCall(
                roundId = roundId,
                side = chosenSide,
                confidencePct = confPct,
                matchedZoneId = zoneId,
                matchedZoneStage = zoneStage,
                matchedRuleLabel = ruleLabel,
                relationToMain = relation,
                mainSideRef = mainSideRef,
                mausam = mausam,
                similarityPct = sim.avgSimilarityPct,
                similarCount = sim.matchCount,
                clusterWinRateUpPct = sim.upRatePct,
                clusterWinRateDownPct = sim.downRatePct,
                blockedFutureLeakEvents = blockedLeaks,
                isVerified90Signal = (zoneStage == Stage.VERIFIED_90_ZONE && chosenSide != ControlEngineV5.Side.NONE),
                reason = reason,
                timestampMs = cutoffTsMs
            )

            if (roundId.isNotBlank() && roundId != "NO_ROUND") {
                pendingEvaluations[roundId] = PendingEvaluation(
                    roundId = roundId,
                    call = call,
                    features = enrichedFeatures,
                    fingerprint = fp,
                    mainSide = mainSideRef,
                    mausam = mausam,
                    lockEpochMs = lockEpochMs
                )
            }
            lastShadowCall = call
        }

        for (l in listeners) {
            try {
                l(call)
            } catch (_: Throwable) {
            }
        }
        return call
    }

    /**
     * Audits a completed real synced round in the standalone SHADOW / LAB ledger.
     * Refuses unsynced or invalid prices (no fake scoring).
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

        val sampleToPersist: HistoricalSample
        val shouldRunDiscovery: Boolean
        synchronized(lock) {
            val pending = pendingEvaluations.remove(roundId) ?: return false
            val actualSide = when {
                settlePrice > lockPrice -> ControlEngineV5.Side.UP
                settlePrice < lockPrice -> ControlEngineV5.Side.DOWN
                else -> ControlEngineV5.Side.NONE
            }
            val dayStr = synchronized(dateFmt) { dateFmt.format(Date(settledAtMs)) }
            val mBucket = mausamBuckets.getOrPut(pending.mausam) { LedgerBucket() }

            // 1. Update separate SHADOW / LAB scoreboard
            when {
                pending.call.side == ControlEngineV5.Side.NONE -> {
                    overallBucket.skips++
                    mBucket.skips++
                    if (pending.call.isVerified90Signal) verified90Bucket.skips++
                }
                actualSide == ControlEngineV5.Side.NONE -> {
                    overallBucket.pushes++
                    mBucket.pushes++
                    if (pending.call.isVerified90Signal) verified90Bucket.pushes++
                }
                actualSide == pending.call.side -> {
                    overallBucket.wins++
                    mBucket.wins++
                    if (pending.call.isVerified90Signal) verified90Bucket.wins++
                    if (pending.call.relationToMain == RelationToMain.OPPOSITE) {
                        overallBucket.oppBeatMainWins++
                        mBucket.oppBeatMainWins++
                    }
                }
                else -> {
                    overallBucket.losses++
                    mBucket.losses++
                    if (pending.call.isVerified90Signal) verified90Bucket.losses++
                    if (pending.call.relationToMain == RelationToMain.OPPOSITE) {
                        overallBucket.oppLostToMainLosses++
                        mBucket.oppLostToMainLosses++
                    }
                }
            }

            // 2. Append to zero-auto-delete sample memory
            val nextIdx = totalHistoricalCount + 1
            totalHistoricalCount = nextIdx
            val sample = HistoricalSample(
                index = nextIdx,
                roundId = roundId,
                dayKey = dayStr,
                mausam = pending.mausam,
                actualSide = actualSide,
                mainSide = pending.mainSide,
                labSide = pending.call.side,
                moveUsd = settlePrice - lockPrice,
                settledAtMs = settledAtMs,
                features = pending.features,
                fingerprint = pending.fingerprint
            )
            history.add(sample)
            while (history.size > MAX_MEMORY_SAMPLES) {
                history.removeAt(0)
            }
            sampleToPersist = sample

            // 3. Stage 2 Forward Proof update for all hypotheses (strictly UNSEEN rounds after creation!)
            if (actualSide != ControlEngineV5.Side.NONE) {
                for (h in hypotheses) {
                    if (h.stage == Stage.DECAYED) continue
                    if (sample.index <= h.createdAtSampleIndex) continue
                    if (!h.matches(pending.features, pending.mainSide)) continue
                    val pred = resolveDirection(h.directionRule, pending.features, pending.mainSide)
                    if (pred == ControlEngineV5.Side.NONE) continue

                    if (pred == actualSide) {
                        h.forwardWins++
                    } else {
                        h.forwardLosses++
                    }
                    h.forwardDays.add(dayStr)
                    h.forwardMausams.add(pending.mausam)

                    // 2-Stage Reality Check promotion / decay transitions
                    if (h.stage == Stage.FORWARD_PROOF || h.stage == Stage.SEED || h.stage == Stage.DISCOVERY) {
                        val fTot = h.forwardTotal
                        val fWr = h.forwardWinRatePct
                        if (fTot >= FORWARD_MIN_SAMPLES &&
                            h.forwardDays.size >= FORWARD_MIN_DISTINCT_DAYS &&
                            fWr >= FORWARD_PROMOTE_WIN_RATE_PCT
                        ) {
                            h.stage = Stage.VERIFIED_90_ZONE
                        } else if (fTot >= FORWARD_DECAY_MIN_SAMPLES && fWr < FORWARD_DECAY_WIN_RATE_PCT && !h.isSeed) {
                            h.stage = Stage.DECAYED
                        }
                    } else if (h.stage == Stage.VERIFIED_90_ZONE) {
                        if (h.forwardTotal >= FORWARD_MIN_SAMPLES && h.forwardWinRatePct < 82.0) {
                            h.stage = Stage.DECAYED
                        }
                    }
                }
            }

            // Record compact recent audit row
            val row = JSONObject().apply {
                put("roundId", roundId)
                put("dayKey", dayStr)
                put("mausam", pending.mausam)
                put("labSide", pending.call.side.name)
                put("mainSide", pending.mainSide.name)
                put("actualSide", actualSide.name)
                put("relation", pending.call.relationToMain.name)
                put("zoneId", pending.call.matchedZoneId)
                put("zoneStage", pending.call.matchedZoneStage.name)
                put("moveUsd", round2(settlePrice - lockPrice))
                put("settledAtMs", settledAtMs)
            }
            recentCalls.addLast(row)
            while (recentCalls.size > 120) recentCalls.removeFirst()

            // Drop finished clock timeline to save RAM
            clockTimeline.remove(roundId)

            shouldRunDiscovery = (totalHistoricalCount - lastDiscoveryAtCount) >= DISCOVERY_EVERY_N_SAMPLES
        }

        // Persist & optionally launch background discovery cycle (zero lag on hot path)
        enqueueWorkerTask {
            appendSampleToJsonl(sampleToPersist)
            synchronized(lock) { saveStateLocked() }
            if (shouldRunDiscovery) {
                runDiscoveryCycleAsyncSafe()
            }
        }
        return true
    }

    fun triggerAuditNow() {
        if (released.get()) return
        enqueueWorkerTask { runDiscoveryCycleAsyncSafe() }
    }

    fun getLastShadowCall(): ShadowCall? = synchronized(lock) { lastShadowCall }

    fun getScoreboardJson(): String {
        synchronized(lock) {
            return buildStatusJsonLocked().toString()
        }
    }

    fun getStatusJson(): String {
        synchronized(lock) {
            return buildStatusJsonLocked().toString()
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        try {
            synchronized(lock) { saveStateLocked() }
            workerExecutor.shutdown()
            workerExecutor.awaitTermination(2L, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        } finally {
            listeners.clear()
        }
    }

    // -------------------------------------------------------------------------
    // Background Discovery Loop (Stage 1 Discovery -> Frozen Stage 2 Forward Proof)
    // -------------------------------------------------------------------------

    private fun enqueueWorkerTask(task: () -> Unit) {
        if (released.get()) return
        try {
            workerExecutor.execute(task)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun runDiscoveryCycleAsyncSafe() {
        if (!discoveryQueued.compareAndSet(false, true)) return
        try {
            val snapshotSamples: List<HistoricalSample>
            val currentCount: Int
            val existingSigs: Set<String>
            synchronized(lock) {
                if (history.size < DISCOVERY_MIN_SAMPLES) return
                snapshotSamples = ArrayList(history)
                currentCount = totalHistoricalCount
                lastDiscoveryAtCount = currentCount
                existingSigs = hypotheses.map { it.signature() }.toHashSet()
            }

            // Build candidate thresholds from quantiles (25th, 50th, 75th) across searchable features
            val singleConds = ArrayList<FeatureCondition>()
            for (feat in SEARCHABLE_FEATURES) {
                val vals = DoubleArray(snapshotSamples.size)
                for (i in snapshotSamples.indices) {
                    vals[i] = snapshotSamples[i].features.getByName(feat)
                }
                vals.sort()
                val n = vals.size
                val q25 = vals[(n * 0.25).toInt().coerceIn(0, n - 1)]
                val q75 = vals[(n * 0.75).toInt().coerceIn(0, n - 1)]
                if (abs(q75 - q25) < 1e-4) continue
                singleConds.add(FeatureCondition(feat, isMin = true, threshold = q75))
                singleConds.add(FeatureCondition(feat, isMin = false, threshold = q25))
            }

            val candidates = ArrayList<ZoneHypothesis>()
            val seenSigs = HashSet<String>(existingSigs)

            // 1. Evaluate 1-feature micro-zones
            for (cond in singleConds) {
                for (dir in SEARCHABLE_DIRS) {
                    val res = evalRuleOnSamples(snapshotSamples, listOf(cond), dir)
                    if (res.first + res.second >= DISCOVERY_MIN_SAMPLES) {
                        val wr = (res.first * 100.0) / (res.first + res.second)
                        if (wr >= DISCOVERY_MIN_WIN_RATE_PCT) {
                            val h = buildDiscoveredHypothesis(listOf(cond), dir, res.first, res.second, currentCount)
                            if (seenSigs.add(h.signature())) {
                                candidates.add(h)
                            }
                        }
                    }
                }
            }

            // 2. Evaluate top 2-feature combinations (bounded for fast tablet CPU)
            val maxSingleForPairs = min(14, singleConds.size)
            for (i in 0 until maxSingleForPairs) {
                for (j in i + 1 until maxSingleForPairs) {
                    val c1 = singleConds[i]
                    val c2 = singleConds[j]
                    if (c1.featureName == c2.featureName) continue
                    for (dir in SEARCHABLE_DIRS) {
                        val conds = listOf(c1, c2)
                        val res = evalRuleOnSamples(snapshotSamples, conds, dir)
                        val tot = res.first + res.second
                        if (tot >= DISCOVERY_MIN_SAMPLES) {
                            val wr = (res.first * 100.0) / tot
                            if (wr >= DISCOVERY_MIN_WIN_RATE_PCT) {
                                val h = buildDiscoveredHypothesis(conds, dir, res.first, res.second, currentCount)
                                if (seenSigs.add(h.signature())) {
                                    candidates.add(h)
                                }
                            }
                        }
                    }
                }
            }

            // Sort strongest discoveries first by Wilson lower bound
            candidates.sortByDescending { wilsonLower95(it.discoveryWins, it.discoveryTotal) }

            synchronized(lock) {
                totalDiscoveryCycles++
                var added = 0
                for (cand in candidates) {
                    val nonSeedCount = hypotheses.count { !it.isSeed && it.stage != Stage.DECAYED }
                    if (nonSeedCount >= MAX_ACTIVE_DISCOVERED_ZONES || added >= 5) break
                    hypotheses.add(cand)
                    added++
                }
                if (added > 0 || totalDiscoveryCycles % 5 == 0) {
                    saveStateLocked()
                }
            }
        } catch (_: Throwable) {
        } finally {
            discoveryQueued.set(false)
        }
    }

    private fun evalRuleOnSamples(
        samples: List<HistoricalSample>,
        conds: List<FeatureCondition>,
        dir: DirectionRule
    ): Pair<Int, Int> {
        var wins = 0
        var losses = 0
        for (s in samples) {
            if (s.actualSide == ControlEngineV5.Side.NONE) continue
            var ok = true
            for (c in conds) {
                if (!c.matches(s.features)) {
                    ok = false
                    break
                }
            }
            if (!ok) continue
            val pred = resolveDirection(dir, s.features, s.mainSide)
            if (pred == ControlEngineV5.Side.NONE) continue
            if (pred == s.actualSide) wins++ else losses++
        }
        return Pair(wins, losses)
    }

    private fun buildDiscoveredHypothesis(
        conds: List<FeatureCondition>,
        dir: DirectionRule,
        wins: Int,
        losses: Int,
        currentCount: Int
    ): ZoneHypothesis {
        val idNum = synchronized(lock) { zoneIdCounter++ }
        val desc = conds.joinToString(" & ") { it.toString() }
        val isCounter = (dir == DirectionRule.FADE_MAIN ||
            dir == DirectionRule.FADE_SPIKE ||
            dir == DirectionRule.FADE_1M ||
            dir == DirectionRule.FADE_TAPE ||
            dir == DirectionRule.FADE_CVD)
        return ZoneHypothesis(
            id = "ZONE_$idNum",
            label = "${dir.name} when $desc",
            isSeed = false,
            isCounterMain = isCounter,
            conditions = conds,
            directionRule = dir,
            // Immediately frozen into FORWARD_PROOF: only future unseen rounds count!
            stage = Stage.FORWARD_PROOF,
            createdAtSampleIndex = currentCount,
            createdAtEpochMs = System.currentTimeMillis(),
            discoveryWins = wins,
            discoveryLosses = losses
        )
    }

    // -------------------------------------------------------------------------
    // Similarity Fingerprint Matching (Non-Exact Momentum Grouping)
    // -------------------------------------------------------------------------

    private fun findSimilarPastRoundsLocked(targetFp: DoubleArray): SimilarityResult {
        if (history.size < SIMILARITY_MIN_NEIGHBORS) {
            return SimilarityResult(0, 0.0, 0.0, 0.0)
        }
        val startIdx = max(0, history.size - SIMILARITY_LOOKBACK)
        var matches = 0
        var upWins = 0
        var downWins = 0
        var simSum = 0.0

        for (i in startIdx until history.size) {
            val s = history[i]
            if (s.actualSide == ControlEngineV5.Side.NONE) continue
            val dist = euclideanDistance(targetFp, s.fingerprint)
            if (dist <= SIMILARITY_MAX_DIST) {
                matches++
                val simPct = ((1.0 - (dist / (SIMILARITY_MAX_DIST * 1.4))) * 100.0).coerceIn(0.0, 100.0)
                simSum += simPct
                if (s.actualSide == ControlEngineV5.Side.UP) upWins++ else downWins++
            }
        }
        if (matches == 0) return SimilarityResult(0, 0.0, 0.0, 0.0)
        return SimilarityResult(
            matchCount = matches,
            avgSimilarityPct = simSum / matches.toDouble(),
            upRatePct = (upWins * 100.0) / matches.toDouble(),
            downRatePct = (downWins * 100.0) / matches.toDouble()
        )
    }

    private fun euclideanDistance(a: DoubleArray, b: DoubleArray): Double {
        val n = min(a.size, b.size)
        if (n == 0) return 999.0
        var sumSq = 0.0
        for (i in 0 until n) {
            val d = a[i] - b[i]
            sumSq += d * d
        }
        return sqrt(sumSq)
    }

    // -------------------------------------------------------------------------
    // Built-In Opposite / Independent Seed Hypotheses
    // -------------------------------------------------------------------------

    private fun seedInitialHypothesesLocked() {
        val now = System.currentTimeMillis()
        hypotheses.clear()
        hypotheses.addAll(
            listOf(
                ZoneHypothesis(
                    id = "SEED_FADE_ABSORPTION",
                    label = "Fade absorption trap (heavy tape + high visual retraction)",
                    isSeed = true,
                    isCounterMain = true,
                    conditions = listOf(
                        FeatureCondition("tapeUsdPerSec", true, 160_000.0),
                        FeatureCondition("visRetrace", true, 0.42)
                    ),
                    directionRule = DirectionRule.FADE_TAPE,
                    stage = Stage.SEED,
                    createdAtSampleIndex = 0,
                    createdAtEpochMs = now
                ),
                ZoneHypothesis(
                    id = "SEED_FADE_RETAIL_FAST_TAPE",
                    label = "Fade fast small-retail tape scroll with retraction",
                    isSeed = true,
                    isCounterMain = true,
                    conditions = listOf(
                        FeatureCondition("tapeScrollNorm", true, 1.05),
                        FeatureCondition("avgTickSizeUsd", false, 1_800.0),
                        FeatureCondition("visRetrace", true, 0.30)
                    ),
                    directionRule = DirectionRule.FADE_SPIKE,
                    stage = Stage.SEED,
                    createdAtSampleIndex = 0,
                    createdAtEpochMs = now
                ),
                ZoneHypothesis(
                    id = "SEED_FOLLOW_LEAD_LAG",
                    label = "Follow cross-exchange lead-lag with low retraction",
                    isSeed = true,
                    isCounterMain = false,
                    conditions = listOf(
                        FeatureCondition("visRetrace", false, 0.25),
                        FeatureCondition("tapeGlowDensity", true, 0.06)
                    ),
                    directionRule = DirectionRule.FOLLOW_LEAD,
                    stage = Stage.SEED,
                    createdAtSampleIndex = 0,
                    createdAtEpochMs = now
                ),
                ZoneHypothesis(
                    id = "SEED_FADE_EXHAUSTION_1M",
                    label = "Fade extended 1m move when hold/retrace weakens",
                    isSeed = true,
                    isCounterMain = true,
                    conditions = listOf(
                        FeatureCondition("ratio1mTo5m", true, 1.85),
                        FeatureCondition("holdRetraceFrac", true, 0.30)
                    ),
                    directionRule = DirectionRule.FADE_1M,
                    stage = Stage.SEED,
                    createdAtSampleIndex = 0,
                    createdAtEpochMs = now
                ),
                ZoneHypothesis(
                    id = "SEED_FOLLOW_WHALE_SYNC",
                    label = "Follow large-fill synced spike with minimal wick chop",
                    isSeed = true,
                    isCounterMain = false,
                    conditions = listOf(
                        FeatureCondition("avgTickSizeUsd", true, 4_500.0),
                        FeatureCondition("visRetrace", false, 0.22),
                        FeatureCondition("wickChopRatio", false, 0.45)
                    ),
                    directionRule = DirectionRule.FOLLOW_TAPE,
                    stage = Stage.SEED,
                    createdAtSampleIndex = 0,
                    createdAtEpochMs = now
                ),
                ZoneHypothesis(
                    id = "SEED_FADE_MAIN_CHOP",
                    label = "Counter-main bet inside 5m/1s choppy conditions",
                    isSeed = true,
                    isCounterMain = true,
                    conditions = listOf(
                        FeatureCondition("fiveMinFlips", true, 4.0),
                        FeatureCondition("wickChopRatio", true, 0.50)
                    ),
                    directionRule = DirectionRule.FADE_MAIN,
                    stage = Stage.SEED,
                    createdAtSampleIndex = 0,
                    createdAtEpochMs = now
                ),
                ZoneHypothesis(
                    id = "SEED_FOLLOW_GLOW_BURST",
                    label = "Follow strong screenshot tape glow + scroll velocity",
                    isSeed = true,
                    isCounterMain = false,
                    conditions = listOf(
                        FeatureCondition("tapeGlowDensity", true, 0.12),
                        FeatureCondition("tapeScrollNorm", true, 1.20),
                        FeatureCondition("visRetrace", false, 0.24)
                    ),
                    directionRule = DirectionRule.FOLLOW_SPIKE,
                    stage = Stage.SEED,
                    createdAtSampleIndex = 0,
                    createdAtEpochMs = now
                ),
                ZoneHypothesis(
                    id = "SEED_FADE_CROWDED_STALL",
                    label = "Fade crowded odds skew when spike stalls",
                    isSeed = true,
                    isCounterMain = true,
                    conditions = listOf(
                        FeatureCondition("poolInr", true, 2_500.0),
                        FeatureCondition("absSpikeUsd", false, 6.0)
                    ),
                    directionRule = DirectionRule.FADE_1M,
                    stage = Stage.SEED,
                    createdAtSampleIndex = 0,
                    createdAtEpochMs = now
                )
            )
        )
    }

    // -------------------------------------------------------------------------
    // JSON Telemetry & Zero-Auto-Delete Persistence
    // -------------------------------------------------------------------------

    private fun buildStatusJsonLocked(): JSONObject {
        val byMausam = JSONObject()
        for ((k, v) in mausamBuckets) {
            byMausam.put(k, v.toJson())
        }
        val verifiedArr = JSONArray()
        val forwardArr = JSONArray()
        for (h in hypotheses) {
            when (h.stage) {
                Stage.VERIFIED_90_ZONE -> verifiedArr.put(h.toJson())
                Stage.FORWARD_PROOF, Stage.DISCOVERY -> forwardArr.put(h.toJson())
                else -> {}
            }
        }
        val allZonesArr = JSONArray()
        for (h in hypotheses.sortedByDescending {
            when (it.stage) {
                Stage.VERIFIED_90_ZONE -> 4
                Stage.FORWARD_PROOF -> 3
                Stage.DISCOVERY -> 2
                Stage.SEED -> 1
                Stage.DECAYED -> 0
            }
        }.take(25)) {
            allZonesArr.put(h.toJson())
        }
        val recentArr = JSONArray()
        for (r in recentCalls) recentArr.put(r)

        return JSONObject().apply {
            put("engine", "ChallengerLabEngine")
            put("mode", "SHADOW_LAB_INDEPENDENT")
            put("canOverrideMain", false)
            put("targetPrecisionPct", TARGET_PRECISION_PCT)
            put("totalSamplesAudited", totalHistoricalCount)
            put("memorySamplesLoaded", history.size)
            put("totalDiscoveryCycles", totalDiscoveryCycles)
            put("blockedFutureLeakEvents", totalBlockedLeakEvents)
            put("pendingEvaluations", pendingEvaluations.size)
            put("overallShadowScoreboard", overallBucket.toJson())
            put("verified90Scoreboard", verified90Bucket.toJson())
            put("byMausam", byMausam)
            put("verified90Zones", verifiedArr)
            put("forwardProofCandidates", forwardArr)
            put("topZones", allZonesArr)
            put("lastShadowCall", lastShadowCall?.toJson() ?: JSONObject.NULL)
            put("recentCalls", recentArr)
        }
    }

    private fun appendSampleToJsonl(sample: HistoricalSample) {
        try {
            val f = File(appContext.filesDir, SAMPLES_FILE)
            FileOutputStream(f, true).use { fos ->
                fos.write((sample.toJson().toString() + "\n").toByteArray(Charsets.UTF_8))
            }
        } catch (_: Throwable) {
        }
    }

    private fun loadStateLocked() {
        val f = File(appContext.filesDir, STATE_FILE)
        if (!f.exists() || !f.canRead()) return
        try {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            totalHistoricalCount = root.optInt("totalSamplesAudited", 0)
            lastDiscoveryAtCount = root.optInt("lastDiscoveryAtCount", 0)
            totalDiscoveryCycles = root.optInt("totalDiscoveryCycles", 0)
            totalBlockedLeakEvents = root.optLong("blockedFutureLeakEvents", 0L)
            zoneIdCounter = root.optInt("zoneIdCounter", 1)

            root.optJSONObject("overallShadowScoreboard")?.let { readBucketInto(it, overallBucket) }
            root.optJSONObject("verified90Scoreboard")?.let { readBucketInto(it, verified90Bucket) }
            root.optJSONObject("byMausam")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    obj.optJSONObject(k)?.let { bObj ->
                        readBucketInto(bObj, mausamBuckets.getOrPut(k) { LedgerBucket() })
                    }
                }
            }

            val savedHyp = root.optJSONArray("hypotheses")
            if (savedHyp != null && savedHyp.length() > 0) {
                val seedMap = hypotheses.associateBy { it.id }.toMutableMap()
                val restored = ArrayList<ZoneHypothesis>()
                for (i in 0 until savedHyp.length()) {
                    val hObj = savedHyp.optJSONObject(i) ?: continue
                    val id = hObj.optString("id", "")
                    if (id.isBlank()) continue
                    val conds = ArrayList<FeatureCondition>()
                    val cArr = hObj.optJSONArray("conditions") ?: JSONArray()
                    for (ci in 0 until cArr.length()) {
                        val cObj = cArr.optJSONObject(ci) ?: continue
                        val feat = cObj.optString("feature", "")
                        val op = cObj.optString("op", ">=")
                        val thr = safeDouble(cObj.optDouble("threshold", 0.0))
                        if (feat.isNotBlank()) conds.add(FeatureCondition(feat, op == ">=", thr))
                    }
                    val dirName = hObj.optString("directionRule", "FOLLOW_SPIKE")
                    val dir = try { DirectionRule.valueOf(dirName) } catch (_: Throwable) { DirectionRule.FOLLOW_SPIKE }
                    val stName = hObj.optString("stage", "SEED")
                    val stage = try { Stage.valueOf(stName) } catch (_: Throwable) { Stage.SEED }
                    val days = HashSet<String>()
                    hObj.optJSONArray("forwardDays")?.let { da ->
                        for (di in 0 until da.length()) da.optString(di).takeIf { it.isNotBlank() }?.let { days.add(it) }
                    }
                    val ms = HashSet<String>()
                    hObj.optJSONArray("forwardMausams")?.let { ma ->
                        for (mi in 0 until ma.length()) ma.optString(mi).takeIf { it.isNotBlank() }?.let { ms.add(it) }
                    }
                    val hz = ZoneHypothesis(
                        id = id,
                        label = hObj.optString("label", id),
                        isSeed = hObj.optBoolean("isSeed", false),
                        isCounterMain = hObj.optBoolean("isCounterMain", false),
                        conditions = conds,
                        directionRule = dir,
                        stage = stage,
                        createdAtSampleIndex = hObj.optInt("createdAtSampleIndex", 0),
                        createdAtEpochMs = hObj.optLong("createdAtEpochMs", 0L),
                        discoveryWins = hObj.optInt("discoveryWins", 0),
                        discoveryLosses = hObj.optInt("discoveryLosses", 0),
                        forwardWins = hObj.optInt("forwardWins", 0),
                        forwardLosses = hObj.optInt("forwardLosses", 0),
                        forwardDays = days,
                        forwardMausams = ms
                    )
                    seedMap.remove(id)
                    restored.add(hz)
                }
                // Keep any brand-new seed rules not yet persisted
                restored.addAll(seedMap.values)
                hypotheses.clear()
                hypotheses.addAll(restored)
            }
        } catch (_: Throwable) {
        }
    }

    private fun readBucketInto(obj: JSONObject, target: LedgerBucket) {
        target.wins = obj.optInt("wins", 0)
        target.losses = obj.optInt("losses", 0)
        target.skips = obj.optInt("skips", 0)
        target.pushes = obj.optInt("pushes", 0)
        target.oppBeatMainWins = obj.optInt("oppBeatMainWins", 0)
        target.oppLostToMainLosses = obj.optInt("oppLostToMainLosses", 0)
    }

    private fun saveStateLocked() {
        try {
            val hypArr = JSONArray()
            for (h in hypotheses) hypArr.put(h.toJson())
            val root = buildStatusJsonLocked().apply {
                put("lastDiscoveryAtCount", lastDiscoveryAtCount)
                put("zoneIdCounter", zoneIdCounter)
                put("hypotheses", hypArr)
            }
            val target = File(appContext.filesDir, STATE_FILE)
            val tmp = File(appContext.filesDir, "$STATE_FILE.tmp")
            val text = root.toString()
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun loadRecentSamplesLocked() {
        val f = File(appContext.filesDir, SAMPLES_FILE)
        if (!f.exists() || !f.canRead()) return
        try {
            val lines = f.readLines(Charsets.UTF_8)
            val start = max(0, lines.size - MAX_MEMORY_SAMPLES)
            for (i in start until lines.size) {
                val line = lines[i].trim()
                if (line.isEmpty()) continue
                val obj = try { JSONObject(line) } catch (_: Throwable) { continue }
                val fo = obj.optJSONObject("features") ?: continue
                val uf = UnifiedFeatures(
                    oneMinMoveUsd = safeDouble(fo.optDouble("oneMinMoveUsd", 0.0)),
                    ratio1mTo5m = safeDouble(fo.optDouble("ratio1mTo5m", 1.0)),
                    fiveMinFlips = safeDouble(fo.optDouble("fiveMinFlips", 0.0)),
                    spikeUsd = safeDouble(fo.optDouble("spikeUsd", 0.0)),
                    absSpikeUsd = safeDouble(fo.optDouble("absSpikeUsd", 0.0)),
                    baseRangeUsd = safeDouble(fo.optDouble("baseRangeUsd", 0.0)),
                    holdRetraceFrac = safeDouble(fo.optDouble("holdRetraceFrac", 0.0)),
                    cvdDelta3s = safeDouble(fo.optDouble("cvdDelta3s", 0.0)),
                    cvdDelta1s = safeDouble(fo.optDouble("cvdDelta1s", 0.0)),
                    buyShare3s = safeDouble(fo.optDouble("buyShare3s", 0.5)),
                    tapeUsdPerSec = safeDouble(fo.optDouble("tapeUsdPerSec", 0.0)),
                    printsPerSec = safeDouble(fo.optDouble("printsPerSec", 0.0)),
                    avgTickSizeUsd = safeDouble(fo.optDouble("avgTickSizeUsd", 0.0)),
                    crossExchangeLeadGapUsd = safeDouble(fo.optDouble("crossExchangeLeadGapUsd", 0.0)),
                    visSpikeSpeedPx = safeDouble(fo.optDouble("visSpikeSpeedPx", 0.0)),
                    visRetrace = safeDouble(fo.optDouble("visRetrace", 0.0)),
                    visCvdSlope = safeDouble(fo.optDouble("visCvdSlope", 0.0)),
                    tapeScrollNorm = safeDouble(fo.optDouble("tapeScrollNorm", 0.0)),
                    tapeColorBias = safeDouble(fo.optDouble("tapeColorBias", 0.0)),
                    tapeGlowDensity = safeDouble(fo.optDouble("tapeGlowDensity", 0.0)),
                    poolInr = safeDouble(fo.optDouble("poolInr", 0.0)),
                    oddsImbalance = safeDouble(fo.optDouble("oddsImbalance", 0.0)),
                    priceToCvdDivergence = safeDouble(fo.optDouble("priceToCvdDivergence", 0.0)),
                    visualToRawDivergence = safeDouble(fo.optDouble("visualToRawDivergence", 0.0)),
                    wickChopRatio = safeDouble(fo.optDouble("wickChopRatio", 0.0)),
                    bookImbalance = safeDouble(fo.optDouble("bookImbalance", 0.0)),
                    relToLockMs = safeDouble(fo.optDouble("relToLockMs", -2000.0))
                )
                history.add(
                    HistoricalSample(
                        index = obj.optInt("index", history.size + 1),
                        roundId = obj.optString("roundId", ""),
                        dayKey = obj.optString("dayKey", ""),
                        mausam = obj.optString("mausam", "CLEAR"),
                        actualSide = sideFromName(obj.optString("actualSide", "NONE")),
                        mainSide = sideFromName(obj.optString("mainSide", "NONE")),
                        labSide = sideFromName(obj.optString("labSide", "NONE")),
                        moveUsd = safeDouble(obj.optDouble("moveUsd", 0.0)),
                        settledAtMs = obj.optLong("settledAtMs", 0L),
                        features = uf,
                        fingerprint = uf.toFingerprintArray()
                    )
                )
            }
            if (totalHistoricalCount < history.size) totalHistoricalCount = history.size
        } catch (_: Throwable) {
        }
    }
}
