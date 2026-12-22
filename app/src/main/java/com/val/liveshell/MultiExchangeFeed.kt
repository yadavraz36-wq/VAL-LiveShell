package com.`val`.liveshell

import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Collections
import java.util.Locale
import java.util.TimeZone
import java.util.TreeMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * VAL OS — predik-lab native aggr-style multi-exchange microstructure stream.
 * Core L2+Trade+Liq venues (4): Binance Futures, Binance Spot, Bybit Linear, OKX Swap.
 * Extra aggr Tape+Liq venues (6): Binance COIN-M, Bybit Inverse, Coinbase, Bitstamp, Deribit, BitMEX.
 * Public read-only WebSockets only (no API keys, no order execution).
 *
 * Emits a lightweight MarketSnapshot every 250ms (4/sec) and exposes full 1s/5s OHLCV bars,
 * synced CVD series, trade tape, and liquidation tape via getChartAndTapeJson().
 */
class MultiExchangeFeed(
    private val listener: Listener
) {
    interface Listener {
        fun onSnapshot(snapshot: MarketSnapshot)
        fun onVenueState(venue: String, connected: Boolean, detail: String)
    }

    enum class Venue(val key: String, val hasBook: Boolean) {
        BINANCE_FUT("bf", true),
        BINANCE_SPOT("bs", true),
        BYBIT_LIN("bb", true),
        OKX_SWAP("okx", true),
        BINANCE_CM("bcm", false),
        BYBIT_INV("bbi", false),
        COINBASE_SPOT("cb", false),
        BITSTAMP_SPOT("bst", false),
        DERIBIT_PERP("db", false),
        BITMEX_PERP("bm", false);

        companion object {
            fun fromKey(k: String): Venue =
                values().firstOrNull { it.key == k } ?: BINANCE_FUT
        }
    }

    data class FeedConfig(
        val settleVenue: Venue = Venue.BINANCE_FUT,
        val bigTradeUsd: Double = 25_000.0,
        val wallThresholdUsd: Double = 150_000.0,
        val absorptionCvdUsd5s: Double = 120_000.0,
        val absorptionMaxPriceMoveUsd: Double = 2.0,
        val fakeoutPopUsd3s: Double = 3.0,
        val fakeoutClusterUsd1500ms: Double = 120_000.0,
        val maxSilenceMs: Long = 1_500L,
        val maxLagSpikeMs: Long = 500L,
        val okxSwapCtValBtc: Double = 0.01,
        val tapeMinUsd: Double = 50_000.0,
        val liqMinUsd: Double = 35_000.0,
        val enableExtraVenues: Boolean = true
    )

    data class BookSummary(
        val bestBid: Double,
        val bestAsk: Double,
        val spread: Double,
        val microPrice: Double,
        val obi20: Double,
        val bidUsd20: Double,
        val askUsd20: Double,
        val topBidWallPrice: Double,
        val topBidWallUsd: Double,
        val topAskWallPrice: Double,
        val topAskWallUsd: Double
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("bid", round2(bestBid))
            put("ask", round2(bestAsk))
            put("spread", round2(spread))
            put("micro", round2(microPrice))
            put("obi20", round4(obi20))
            put("bidUsd20", bidUsd20.toLong())
            put("askUsd20", askUsd20.toLong())
            put("bidWallPx", round2(topBidWallPrice))
            put("bidWallUsd", topBidWallUsd.toLong())
            put("askWallPx", round2(topAskWallPrice))
            put("askWallUsd", topAskWallUsd.toLong())
        }
    }

    data class Candle1s(
        val secEpoch: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val buyUsd: Double,
        val sellUsd: Double,
        val prints: Int
    ) {
        val range: Double get() = max(0.0, high - low)
        val body: Double get() = abs(close - open)
        val upperWick: Double get() = max(0.0, high - max(open, close))
        val lowerWick: Double get() = max(0.0, min(open, close) - low)
        val bodyRatio: Double get() = if (range > 0.0) body / range else 0.0

        fun toJson(): JSONObject = JSONObject().apply {
            put("sec", secEpoch)
            put("o", round2(open))
            put("h", round2(high))
            put("l", round2(low))
            put("c", round2(close))
            put("buyUsd", buyUsd.toLong())
            put("sellUsd", sellUsd.toLong())
            put("n", prints)
            put("bodyR", round4(bodyRatio))
            put("uWick", round2(upperWick))
            put("lWick", round2(lowerWick))
        }
    }

    data class OhlcvBar(
        val secEpoch: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val aggBuyUsd: Double,
        val aggSellUsd: Double,
        val prints: Int,
        val cvdClose: Double
    ) {
        val range: Double get() = max(0.0, high - low)
        val body: Double get() = abs(close - open)
        val upperWick: Double get() = max(0.0, high - max(open, close))
        val lowerWick: Double get() = max(0.0, min(open, close) - low)
        val bodyRatio: Double get() = if (range > 0.0) body / range else 0.0

        fun toJson(): JSONObject = JSONObject().apply {
            put("sec", secEpoch)
            put("o", round2(open))
            put("h", round2(high))
            put("l", round2(low))
            put("c", round2(close))
            put("buyUsd", aggBuyUsd.toLong())
            put("sellUsd", aggSellUsd.toLong())
            put("n", prints)
            put("bodyR", round4(bodyRatio))
            put("uWick", round2(upperWick))
            put("lWick", round2(lowerWick))
            put("cvd", cvdClose.toLong())
        }
    }

    data class TapeItem(
        val tsMs: Long,
        val venue: String,
        val price: Double,
        val usd: Double,
        val isBuy: Boolean,
        val isLiq: Boolean = false
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ts", tsMs)
            put("v", venue)
            put("px", round2(price))
            put("usd", usd.toLong())
            put("buy", isBuy)
            if (isLiq) put("liq", true)
        }
    }

    data class MarketSnapshot(
        val tsMs: Long,
        val settleVenue: String,
        val settlePrice: Double,
        val venuePrices: Map<String, Double>,
        val venueConnected: Map<String, Boolean>,
        val venueSilenceMs: Map<String, Long>,
        val venueLagMs: Map<String, Long>,
        val venueErrors: Map<String, String>,
        val feedValid: Boolean,
        val invalidReason: String,
        val maxLagMs: Long,
        val cvdTotal: Double,
        val cvdByVenue: Map<String, Double>,
        val cvdDelta3s: Double,
        val cvdDelta5s: Double,
        val cvdDelta10s: Double,
        val cvdDelta30s: Double,
        val buyBurst500: Double,
        val sellBurst500: Double,
        val buyBurst1500: Double,
        val sellBurst1500: Double,
        val buyPrints1500: Int,
        val sellPrints1500: Int,
        val bigBuyUsd1500: Double,
        val bigSellUsd1500: Double,
        val printsPerSec: Double,
        val liqLongUsd5s: Double,
        val liqShortUsd5s: Double,
        val liqCount5s: Int,
        val wallPulledBidUsd2s: Double,
        val wallPulledAskUsd2s: Double,
        val priceMove1s: Double,
        val priceMove3s: Double,
        val priceMove5s: Double,
        val priceMove10s: Double,
        val pricePer100kCvd3s: Double,
        val absorptionFlag: String,
        val fakeoutFlag: String,
        val spotPerpBasis: Double,
        val leadLagSpread: Double,
        val ofiZScore: Double,
        val primaryBook: BookSummary,
        val venueObi: Map<String, Double>,
        val activeCandle: Candle1s?,
        val prevCandle: Candle1s?,
        val wallAddedBidUsd2s: Double = 0.0,
        val wallAddedAskUsd2s: Double = 0.0,
        val wallFilledBidUsd2s: Double = 0.0,
        val wallFilledAskUsd2s: Double = 0.0,
        val activeCandle5s: OhlcvBar? = null,
        val prevCandle5s: OhlcvBar? = null,
        val extraVenuesConnected: Int = 0,
        val tapeTop: List<TapeItem> = emptyList(),
        val liqTop: List<TapeItem> = emptyList(),
        val tapeMinUsd: Double = 50_000.0,
        val liqMinUsd: Double = 35_000.0
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ts", tsMs)
            put("sv", settleVenue)
            put("px", round2(settlePrice))
            put("valid", feedValid)
            put("invR", invalidReason)
            put("maxLag", maxLagMs)
            put("vPx", JSONObject().apply {
                venuePrices.forEach { (k, v) -> put(k, round2(v)) }
            })
            put("vConn", JSONObject().apply {
                venueConnected.forEach { (k, v) -> put(k, v) }
            })
            put("vSil", JSONObject().apply {
                venueSilenceMs.forEach { (k, v) -> put(k, v) }
            })
            put("vLag", JSONObject().apply {
                venueLagMs.forEach { (k, v) -> put(k, v) }
            })
            put("vErr", JSONObject().apply {
                venueErrors.forEach { (k, v) -> if (v.isNotEmpty()) put(k, v) }
            })
            put("cvd", cvdTotal.toLong())
            put("cvdV", JSONObject().apply {
                cvdByVenue.forEach { (k, v) -> put(k, v.toLong()) }
            })
            put("dCvd3", cvdDelta3s.toLong())
            put("dCvd5", cvdDelta5s.toLong())
            put("dCvd10", cvdDelta10s.toLong())
            put("dCvd30", cvdDelta30s.toLong())
            put("bb500", buyBurst500.toLong())
            put("sb500", sellBurst500.toLong())
            put("bb1500", buyBurst1500.toLong())
            put("sb1500", sellBurst1500.toLong())
            put("bp1500", buyPrints1500)
            put("sp1500", sellPrints1500)
            put("bigB", bigBuyUsd1500.toLong())
            put("bigS", bigSellUsd1500.toLong())
            put("pps", round2(printsPerSec))
            put("liqL5", liqLongUsd5s.toLong())
            put("liqS5", liqShortUsd5s.toLong())
            put("liqN5", liqCount5s)
            put("pullB", wallPulledBidUsd2s.toLong())
            put("pullA", wallPulledAskUsd2s.toLong())
            put("addB", wallAddedBidUsd2s.toLong())
            put("addA", wallAddedAskUsd2s.toLong())
            put("fillB", wallFilledBidUsd2s.toLong())
            put("fillA", wallFilledAskUsd2s.toLong())
            put("mv1", round2(priceMove1s))
            put("mv3", round2(priceMove3s))
            put("mv5", round2(priceMove5s))
            put("mv10", round2(priceMove10s))
            put("eff3", round4(pricePer100kCvd3s))
            put("abs", absorptionFlag)
            put("fake", fakeoutFlag)
            put("basisSP", round2(spotPerpBasis))
            put("llSprd", round2(leadLagSpread))
            put("ofiZ", round4(ofiZScore))
            put("book", primaryBook.toJson())
            put("vObi", JSONObject().apply {
                venueObi.forEach { (k, v) -> put(k, round4(v)) }
            })
            if (activeCandle != null) put("c1Now", activeCandle.toJson())
            if (prevCandle != null) put("c1Prev", prevCandle.toJson())
            if (activeCandle5s != null) put("c5Now", activeCandle5s.toJson())
            if (prevCandle5s != null) put("c5Prev", prevCandle5s.toJson())
            put("extraConn", extraVenuesConnected)
            put("tapeMin", tapeMinUsd.toLong())
            put("liqMin", liqMinUsd.toLong())
            if (tapeTop.isNotEmpty()) {
                put("tapeTop", JSONArray().apply { tapeTop.forEach { put(it.toJson()) } })
            }
            if (liqTop.isNotEmpty()) {
                put("liqTop", JSONArray().apply { liqTop.forEach { put(it.toJson()) } })
            }
        }
    }

    private data class TradeRec(
        val elapsedMs: Long,
        val venue: Venue,
        val price: Double,
        val usd: Double,
        val isBuy: Boolean
    )

    private data class LiqRec(
        val elapsedMs: Long,
        val venue: Venue,
        val price: Double,
        val usd: Double,
        val isLongLiq: Boolean
    )

    private data class WallEventRec(
        val elapsedMs: Long,
        val venue: Venue,
        val isBid: Boolean,
        val usd: Double,
        val kind: Int // 0 = PULL, 1 = ADD, 2 = FILL
    )

    private data class PointRec(
        val elapsedMs: Long,
        val value: Double
    )

    private data class CvdSecPoint(
        val secEpoch: Long,
        val cvd: Double
    )

    private class VenueRuntime(val venue: Venue) {
        @Volatile var socket: WebSocket? = null
        @Volatile var connected: Boolean = false
        @Volatile var lastRecvElapsedMs: Long = 0L
        @Volatile var lastTradeElapsedMs: Long = 0L
        @Volatile var minRawClockOffsetMs: Long = Long.MAX_VALUE
        @Volatile var lastAdjustedLagMs: Long = -1L
        @Volatile var reconnectAttempt: Int = 0
        @Volatile var lastError: String = ""
        @Volatile var reconnectFuture: ScheduledFuture<*>? = null

        var lastPrice: Double = 0.0
        var cvd: Double = 0.0

        val bids: TreeMap<Double, Double> = TreeMap(Collections.reverseOrder())
        val asks: TreeMap<Double, Double> = TreeMap()
        val prevBidUsd: HashMap<Double, Double> = HashMap()
        val prevAskUsd: HashMap<Double, Double> = HashMap()
    }

    companion object {
        private const val TAG = "MultiExchangeFeed"

        private const val URL_BINANCE_FUT =
            "wss://fstream.binance.com/stream?streams=btcusdt@aggTrade/btcusdt@depth20@100ms/btcusdt@forceOrder"
        private const val URL_BINANCE_SPOT =
            "wss://stream.binance.com:9443/stream?streams=btcusdt@aggTrade/btcusdt@depth20@100ms"
        private const val URL_BYBIT_LIN =
            "wss://stream.bybit.com/v5/public/linear"
        private const val URL_OKX_PUB =
            "wss://ws.okx.com:8443/ws/v5/public"

        // Extra aggr-style BTC markets
        private const val URL_BINANCE_CM =
            "wss://dstream.binance.com/stream?streams=btcusd_perp@aggTrade/btcusd_perp@forceOrder"
        private const val URL_BYBIT_INV =
            "wss://stream.bybit.com/v5/public/inverse"
        private const val URL_COINBASE =
            "wss://ws-feed.exchange.coinbase.com"
        private const val URL_BITSTAMP =
            "wss://ws.bitstamp.net"
        private const val URL_DERIBIT =
            "wss://www.deribit.com/ws/api/v2"
        private const val URL_BITMEX =
            "wss://ws.bitmex.com/realtime?subscribe=trade:XBTUSD,liquidation:XBTUSD"

        private const val EMIT_INTERVAL_MS = 250L
        private const val HEARTBEAT_INTERVAL_SEC = 20L
        private const val TRADE_RETENTION_MS = 10_000L
        private const val LIQ_RETENTION_MS = 10_000L
        private const val WALL_RETENTION_MS = 3_000L
        private const val HISTORY_RETENTION_MS = 35_000L
        private const val OFI_RETENTION_MS = 60_000L
        private const val OKX_MAX_LEVELS = 60

        private const val MAX_BARS_1S = 180
        private const val MAX_BARS_5S = 120
        private const val MAX_TAPE_TRADES = 120
        private const val MAX_TAPE_LIQS = 60
        private const val TAPE_TRADE_FLOOR_USD = 10_000.0
        private const val TAPE_LIQ_FLOOR_USD = 5_000.0

        private const val WALL_PULL = 0
        private const val WALL_ADD = 1
        private const val WALL_FILL = 2

        private val isoUtcFmt = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
        }

        private fun parseIsoUtcMs(raw: String): Long {
            if (raw.length < 19) return 0L
            return try {
                val base = raw.substring(0, 19)
                val frac = if (raw.length > 20 && raw[19] == '.') {
                    val digits = raw.substring(20).takeWhile { it.isDigit() }
                    digits.padEnd(3, '0').substring(0, 3)
                } else "000"
                isoUtcFmt.get()?.parse("${base}.${frac}Z")?.time ?: 0L
            } catch (_: Throwable) {
                0L
            }
        }

        private fun round2(v: Double): Double =
            if (v.isFinite()) kotlin.math.round(v * 100.0) / 100.0 else 0.0

        private fun round4(v: Double): Double =
            if (v.isFinite()) kotlin.math.round(v * 10_000.0) / 10_000.0 else 0.0
    }

    @Volatile
    private var config: FeedConfig = FeedConfig()

    private val running = AtomicBoolean(false)
    private val lock = Any()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var scheduler: ScheduledExecutorService? = null
    private val runtimes = Venue.values().associateWith { VenueRuntime(it) }

    // Protected by `lock`
    private val trades = ArrayDeque<TradeRec>()
    private val liqs = ArrayDeque<LiqRec>()
    private val wallEvents = ArrayDeque<WallEventRec>()
    private val settlePxHistory = ArrayDeque<PointRec>()
    private val cvdHistory = ArrayDeque<PointRec>()
    private val ofiHistory = ArrayDeque<PointRec>()

    private val bars1sHist = ArrayDeque<OhlcvBar>()
    private val bars5sHist = ArrayDeque<OhlcvBar>()
    private val cvd1sHist = ArrayDeque<CvdSecPoint>()
    private val recentTape = ArrayDeque<TapeItem>()
    private val recentLiqTape = ArrayDeque<TapeItem>()

    private var cvdTotal: Double = 0.0
    private var curCandle: Candle1s? = null
    private var prevCandle: Candle1s? = null
    private var curBar1s: OhlcvBar? = null
    private var curBar5s: OhlcvBar? = null
    private var prevBar5s: OhlcvBar? = null
    @Volatile private var activeSettleVenue: Venue = Venue.BINANCE_FUT

    fun isRunning(): Boolean = running.get()

    fun updateConfig(newConfig: FeedConfig) {
        val prevExtra = config.enableExtraVenues
        config = newConfig
        activeSettleVenue = newConfig.settleVenue
        if (running.get() && prevExtra != newConfig.enableExtraVenues) {
            toggleExtraVenuesInternal(newConfig.enableExtraVenues)
        }
    }

    fun updateTapeThresholds(tapeMinUsd: Double, liqMinUsd: Double, bigTradeUsd: Double = config.bigTradeUsd) {
        config = config.copy(
            tapeMinUsd = tapeMinUsd.coerceIn(TAPE_TRADE_FLOOR_USD, 10_000_000.0),
            liqMinUsd = liqMinUsd.coerceIn(TAPE_LIQ_FLOOR_USD, 5_000_000.0),
            bigTradeUsd = bigTradeUsd.coerceIn(5_000.0, 5_000_000.0)
        )
    }

    fun setExtraVenuesEnabled(enabled: Boolean) {
        val prev = config.enableExtraVenues
        config = config.copy(enableExtraVenues = enabled)
        if (running.get() && prev != enabled) {
            toggleExtraVenuesInternal(enabled)
        }
    }

    fun getConfig(): FeedConfig = config

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "VAL-MarketExec").apply { isDaemon = true }
        }
        scheduler = exec

        val cfg = config
        Venue.values().forEach { v ->
            if (v.hasBook || cfg.enableExtraVenues) {
                connectVenue(v)
            }
        }

        exec.scheduleAtFixedRate({
            if (!running.get()) return@scheduleAtFixedRate
            try {
                listener.onSnapshot(buildSnapshot())
            } catch (t: Throwable) {
                Log.e(TAG, "Snapshot emit failed", t)
            }
        }, EMIT_INTERVAL_MS, EMIT_INTERVAL_MS, TimeUnit.MILLISECONDS)

        exec.scheduleAtFixedRate({
            if (!running.get()) return@scheduleAtFixedRate
            sendAppHeartbeats()
        }, HEARTBEAT_INTERVAL_SEC, HEARTBEAT_INTERVAL_SEC, TimeUnit.SECONDS)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runtimes.values.forEach { rt -> closeVenueSocket(rt, "predik-lab pause") }
        scheduler?.shutdownNow()
        scheduler = null
    }

    fun resetSessionCounters() {
        synchronized(lock) {
            trades.clear()
            liqs.clear()
            wallEvents.clear()
            settlePxHistory.clear()
            cvdHistory.clear()
            ofiHistory.clear()
            bars1sHist.clear()
            bars5sHist.clear()
            cvd1sHist.clear()
            recentTape.clear()
            recentLiqTape.clear()
            cvdTotal = 0.0
            curCandle = null
            prevCandle = null
            curBar1s = null
            curBar5s = null
            prevBar5s = null
            runtimes.values.forEach { it.cvd = 0.0 }
        }
    }

    /**
     * On-demand payload for aggr-style 1s/5s candlestick chart, CVD curve, and filtered tapes.
     * Kept separate from 250ms MarketSnapshot.toJson() to avoid WebView GC stalls.
     */
    fun getChartAndTapeJson(
        max1s: Int = 120,
        max5s: Int = 80,
        maxTape: Int = 40,
        maxLiqs: Int = 25,
        minTapeUsd: Double = -1.0,
        minLiqUsd: Double = -1.0
    ): JSONObject {
        val cfg = config
        val effTapeMin = if (minTapeUsd >= 0.0) minTapeUsd else cfg.tapeMinUsd
        val effLiqMin = if (minLiqUsd >= 0.0) minLiqUsd else cfg.liqMinUsd

        val out1s = JSONArray()
        val out5s = JSONArray()
        val outCvd = JSONArray()
        val outTape = JSONArray()
        val outLiqs = JSONArray()
        val sv: String
        val cvdNow: Double

        synchronized(lock) {
            sv = activeSettleVenue.key
            cvdNow = cvdTotal

            val list1s = ArrayList<OhlcvBar>(bars1sHist.size + 1)
            list1s.addAll(bars1sHist)
            curBar1s?.let { list1s.add(it) }
            val start1s = max(0, list1s.size - max1s.coerceIn(10, MAX_BARS_1S))
            for (i in start1s until list1s.size) out1s.put(list1s[i].toJson())

            val list5s = ArrayList<OhlcvBar>(bars5sHist.size + 1)
            list5s.addAll(bars5sHist)
            curBar5s?.let { list5s.add(it) }
            val start5s = max(0, list5s.size - max5s.coerceIn(10, MAX_BARS_5S))
            for (i in start5s until list5s.size) out5s.put(list5s[i].toJson())

            val listCvd = ArrayList<CvdSecPoint>(cvd1sHist.size + 1)
            listCvd.addAll(cvd1sHist)
            curBar1s?.let { listCvd.add(CvdSecPoint(it.secEpoch, it.cvdClose)) }
            val startC = max(0, listCvd.size - max1s.coerceIn(10, MAX_BARS_1S))
            for (i in startC until listCvd.size) {
                val pt = listCvd[i]
                outCvd.put(JSONObject().put("sec", pt.secEpoch).put("cvd", pt.cvd.toLong()))
            }

            // Tape & liq newest-first
            val tCap = maxTape.coerceIn(5, MAX_TAPE_TRADES)
            var tCount = 0
            val tIter = recentTape.descendingIterator()
            while (tIter.hasNext() && tCount < tCap) {
                val item = tIter.next()
                if (item.usd >= effTapeMin) {
                    outTape.put(item.toJson())
                    tCount++
                }
            }

            val lCap = maxLiqs.coerceIn(5, MAX_TAPE_LIQS)
            var lCount = 0
            val lIter = recentLiqTape.descendingIterator()
            while (lIter.hasNext() && lCount < lCap) {
                val item = lIter.next()
                if (item.usd >= effLiqMin) {
                    outLiqs.put(item.toJson())
                    lCount++
                }
            }
        }

        return JSONObject().apply {
            put("ts", System.currentTimeMillis())
            put("sv", sv)
            put("cvd", cvdNow.toLong())
            put("tapeMin", effTapeMin.toLong())
            put("liqMin", effLiqMin.toLong())
            put("bars1s", out1s)
            put("bars5s", out5s)
            put("cvd1s", outCvd)
            put("tape", outTape)
            put("liqs", outLiqs)
        }
    }

    private fun toggleExtraVenuesInternal(enable: Boolean) {
        Venue.values().filter { !it.hasBook }.forEach { v ->
            val rt = runtimes.getValue(v)
            if (enable) {
                if (rt.socket == null) connectVenue(v)
            } else {
                closeVenueSocket(rt, "extra venues disabled")
            }
        }
    }

    private fun closeVenueSocket(rt: VenueRuntime, reason: String) {
        rt.reconnectFuture?.cancel(false)
        rt.reconnectFuture = null
        rt.connected = false
        try {
            rt.socket?.close(1000, reason)
        } catch (_: Throwable) {
        }
        rt.socket = null
    }

    private fun pickEffectiveSettleVenue(nowElapsed: Long, cfg: FeedConfig): Venue {
        val preferred = runtimes.getValue(cfg.settleVenue)
        val prefSil = if (preferred.lastTradeElapsedMs > 0L) nowElapsed - preferred.lastTradeElapsedMs else 99_999L
        if (preferred.connected && preferred.lastPrice > 0.0 && prefSil <= cfg.maxSilenceMs * 2) {
            return cfg.settleVenue
        }
        val bookOrder = listOf(
            cfg.settleVenue,
            Venue.BINANCE_SPOT,
            Venue.BINANCE_FUT,
            Venue.BYBIT_LIN,
            Venue.OKX_SWAP
        ).distinct()
        for (v in bookOrder) {
            val rt = runtimes.getValue(v)
            val sil = if (rt.lastTradeElapsedMs > 0L) nowElapsed - rt.lastTradeElapsedMs else 99_999L
            if (rt.connected && rt.lastPrice > 0.0 && sil <= cfg.maxSilenceMs * 4) return v
        }
        for (v in bookOrder) {
            if (runtimes.getValue(v).lastPrice > 0.0) return v
        }
        for (v in Venue.values()) {
            val rt = runtimes.getValue(v)
            if (rt.connected && rt.lastPrice > 0.0) return v
        }
        return cfg.settleVenue
    }

    private fun connectVenue(venue: Venue) {
        if (!running.get()) return
        if (!venue.hasBook && !config.enableExtraVenues) return
        val rt = runtimes.getValue(venue)
        val url = when (venue) {
            Venue.BINANCE_FUT -> URL_BINANCE_FUT
            Venue.BINANCE_SPOT -> URL_BINANCE_SPOT
            Venue.BYBIT_LIN -> URL_BYBIT_LIN
            Venue.OKX_SWAP -> URL_OKX_PUB
            Venue.BINANCE_CM -> URL_BINANCE_CM
            Venue.BYBIT_INV -> URL_BYBIT_INV
            Venue.COINBASE_SPOT -> URL_COINBASE
            Venue.BITSTAMP_SPOT -> URL_BITSTAMP
            Venue.DERIBIT_PERP -> URL_DERIBIT
            Venue.BITMEX_PERP -> URL_BITMEX
        }
        try {
            rt.socket?.cancel()
        } catch (_: Throwable) {
        }
        val req = Request.Builder().url(url).build()
        rt.socket = client.newWebSocket(req, createSocketListener(venue, rt))
    }

    private fun scheduleReconnect(venue: Venue, rt: VenueRuntime, reason: String) {
        rt.connected = false
        rt.lastError = reason
        listener.onVenueState(venue.key, false, reason)
        if (!running.get()) return
        if (!venue.hasBook && !config.enableExtraVenues) return
        val exec = scheduler ?: return
        val attempt = min(rt.reconnectAttempt + 1, 6)
        rt.reconnectAttempt = attempt
        val delayMs = min(15_000L, 500L shl attempt)
        rt.reconnectFuture?.cancel(false)
        rt.reconnectFuture = exec.schedule({
            if (running.get() && (venue.hasBook || config.enableExtraVenues)) connectVenue(venue)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun sendAppHeartbeats() {
        listOf(Venue.BYBIT_LIN, Venue.BYBIT_INV).forEach { v ->
            val rt = runtimes.getValue(v)
            if (rt.connected) try { rt.socket?.send("""{"op":"ping"}""") } catch (_: Throwable) {}
        }
        runtimes.getValue(Venue.OKX_SWAP).let { rt ->
            if (rt.connected) try { rt.socket?.send("ping") } catch (_: Throwable) {}
        }
        runtimes.getValue(Venue.DERIBIT_PERP).let { rt ->
            if (rt.connected) try { rt.socket?.send("""{"jsonrpc":"2.0","id":99,"method":"public/test"}""") } catch (_: Throwable) {}
        }
        runtimes.getValue(Venue.BITMEX_PERP).let { rt ->
            if (rt.connected) try { rt.socket?.send("ping") } catch (_: Throwable) {}
        }
    }

    private fun createSocketListener(venue: Venue, rt: VenueRuntime): WebSocketListener =
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                rt.connected = true
                rt.reconnectAttempt = 0
                rt.lastError = ""
                rt.lastRecvElapsedMs = SystemClock.elapsedRealtime()
                try {
                    when (venue) {
                        Venue.BYBIT_LIN -> webSocket.send(
                            """{"op":"subscribe","args":["publicTrade.BTCUSDT","orderbook.50.BTCUSDT","allLiquidation.BTCUSDT"]}"""
                        )
                        Venue.BYBIT_INV -> webSocket.send(
                            """{"op":"subscribe","args":["publicTrade.BTCUSD","allLiquidation.BTCUSD"]}"""
                        )
                        Venue.OKX_SWAP -> webSocket.send(
                            """{"op":"subscribe","args":[{"channel":"trades","instId":"BTC-USDT-SWAP"},{"channel":"books","instId":"BTC-USDT-SWAP"},{"channel":"liquidation-orders","instType":"SWAP"}]}"""
                        )
                        Venue.COINBASE_SPOT -> webSocket.send(
                            """{"type":"subscribe","product_ids":["BTC-USD"],"channels":["matches"]}"""
                        )
                        Venue.BITSTAMP_SPOT -> webSocket.send(
                            """{"event":"bts:subscribe","data":{"channel":"live_trades_btcusd"}}"""
                        )
                        Venue.DERIBIT_PERP -> webSocket.send(
                            """{"jsonrpc":"2.0","id":1,"method":"public/subscribe","params":{"channels":["trades.BTC-PERPETUAL.100ms"]}}"""
                        )
                        else -> Unit
                    }
                } catch (_: Throwable) {
                }
                listener.onVenueState(venue.key, true, "connected")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val nowElapsed = SystemClock.elapsedRealtime()
                val nowWall = System.currentTimeMillis()
                rt.lastRecvElapsedMs = nowElapsed
                if (text == "pong" || text == "ping") return
                try {
                    when (venue) {
                        Venue.BINANCE_FUT, Venue.BINANCE_SPOT ->
                            handleBinance(venue, rt, text, nowElapsed, nowWall, isCoinM = false)
                        Venue.BINANCE_CM ->
                            handleBinance(venue, rt, text, nowElapsed, nowWall, isCoinM = true)
                        Venue.BYBIT_LIN ->
                            handleBybit(venue, rt, text, nowElapsed, nowWall, isInverseUsd = false)
                        Venue.BYBIT_INV ->
                            handleBybit(venue, rt, text, nowElapsed, nowWall, isInverseUsd = true)
                        Venue.OKX_SWAP ->
                            handleOkx(rt, text, nowElapsed, nowWall)
                        Venue.COINBASE_SPOT ->
                            handleCoinbase(rt, text, nowElapsed, nowWall)
                        Venue.BITSTAMP_SPOT ->
                            handleBitstamp(rt, text, nowElapsed, nowWall)
                        Venue.DERIBIT_PERP ->
                            handleDeribit(rt, text, nowElapsed, nowWall)
                        Venue.BITMEX_PERP ->
                            handleBitmex(rt, text, nowElapsed, nowWall)
                    }
                } catch (t: Throwable) {
                    rt.lastError = t.message?.take(60) ?: "parse_err"
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scheduleReconnect(venue, rt, "closed:$code")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                scheduleReconnect(venue, rt, t.message?.take(60) ?: "ws_fail")
            }
        }

    private fun recordLag(rt: VenueRuntime, exchangeTsMs: Long, nowWallMs: Long) {
        if (exchangeTsMs <= 0L) return
        val rawOffset = nowWallMs - exchangeTsMs
        if (rawOffset < rt.minRawClockOffsetMs) {
            rt.minRawClockOffsetMs = rawOffset
        }
        val adj = rawOffset - rt.minRawClockOffsetMs
        rt.lastAdjustedLagMs = max(0L, adj)
    }

    private fun handleBinance(
        venue: Venue,
        rt: VenueRuntime,
        raw: String,
        nowElapsed: Long,
        nowWall: Long,
        isCoinM: Boolean
    ) {
        val root = JSONObject(raw)
        val stream = root.optString("stream")
        val data = root.optJSONObject("data") ?: root
        when {
            stream.contains("@aggTrade") || data.optString("e") == "aggTrade" -> {
                val px = data.optString("p").toDoubleOrNull() ?: return
                val qRaw = data.optString("q").toDoubleOrNull() ?: return
                val exTs = data.optLong("T", data.optLong("E", 0L))
                val isBuy = !data.optBoolean("m", false)
                recordLag(rt, exTs, nowWall)
                val usd = if (isCoinM) qRaw * 100.0 else px * qRaw
                val qtyBtc = if (px > 0.0) usd / px else 0.0
                onTrade(venue, rt, px, qtyBtc, isBuy, nowElapsed, nowWall)
            }
            stream.contains("@depth") || data.has("b") || data.has("bids") -> {
                val exTs = data.optLong("E", 0L)
                recordLag(rt, exTs, nowWall)
                val bidsArr = data.optJSONArray("b") ?: data.optJSONArray("bids")
                val asksArr = data.optJSONArray("a") ?: data.optJSONArray("asks")
                if (bidsArr != null || asksArr != null) {
                    onBookUpdate(
                        rt = rt,
                        isSnapshot = true,
                        bidsArr = bidsArr,
                        asksArr = asksArr,
                        qtyMultiplier = 1.0,
                        nowElapsed = nowElapsed,
                        pruneMax = 0
                    )
                }
            }
            stream.contains("@forceOrder") || data.optString("e") == "forceOrder" -> {
                val o = data.optJSONObject("o") ?: return
                val ap = o.optString("ap").toDoubleOrNull() ?: 0.0
                val px = if (ap > 0.0) ap else (o.optString("p").toDoubleOrNull() ?: return)
                val qRaw = o.optString("q").toDoubleOrNull() ?: return
                val exTs = o.optLong("T", data.optLong("E", 0L))
                val isLongLiq = o.optString("S").equals("SELL", ignoreCase = true)
                recordLag(rt, exTs, nowWall)
                val usd = if (isCoinM) qRaw * 100.0 else px * qRaw
                onLiquidation(venue, px, usd, isLongLiq, nowElapsed, nowWall)
            }
        }
    }

    private fun handleBybit(
        venue: Venue,
        rt: VenueRuntime,
        raw: String,
        nowElapsed: Long,
        nowWall: Long,
        isInverseUsd: Boolean
    ) {
        val root = JSONObject(raw)
        if (root.has("op")) {
            if (root.has("success") && !root.optBoolean("success", true)) {
                rt.lastError = root.optString("ret_msg").take(60)
            }
            return
        }
        val topic = root.optString("topic")
        val msgTs = root.optLong("ts", 0L)
        if (msgTs > 0L) recordLag(rt, msgTs, nowWall)

        when {
            topic.startsWith("publicTrade") -> {
                val arr = root.optJSONArray("data") ?: return
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val px = item.optString("p").toDoubleOrNull() ?: continue
                    val vRaw = item.optString("v").toDoubleOrNull() ?: continue
                    val qtyBtc = if (isInverseUsd) (if (px > 0.0) vRaw / px else 0.0) else vRaw
                    val isBuy = item.optString("S").equals("Buy", ignoreCase = true)
                    onTrade(venue, rt, px, qtyBtc, isBuy, nowElapsed, nowWall)
                }
            }
            topic.startsWith("orderbook") -> {
                val data = root.optJSONObject("data") ?: return
                val isSnap = root.optString("type").equals("snapshot", ignoreCase = true)
                onBookUpdate(
                    rt = rt,
                    isSnapshot = isSnap,
                    bidsArr = data.optJSONArray("b"),
                    asksArr = data.optJSONArray("a"),
                    qtyMultiplier = 1.0,
                    nowElapsed = nowElapsed,
                    pruneMax = 60
                )
            }
            topic.startsWith("allLiquidation") || topic.startsWith("liquidation") -> {
                val arr = root.optJSONArray("data")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        parseBybitLiqItem(venue, arr.optJSONObject(i), isInverseUsd, nowElapsed, nowWall)
                    }
                } else {
                    parseBybitLiqItem(venue, root.optJSONObject("data"), isInverseUsd, nowElapsed, nowWall)
                }
            }
        }
    }

    private fun parseBybitLiqItem(
        venue: Venue,
        item: JSONObject?,
        isInverseUsd: Boolean,
        nowElapsed: Long,
        nowWall: Long
    ) {
        if (item == null) return
        val px = item.optString("p", item.optString("price")).toDoubleOrNull() ?: return
        val vRaw = item.optString("v", item.optString("size")).toDoubleOrNull() ?: return
        val side = item.optString("S", item.optString("side"))
        val isLongLiq = side.equals("Sell", ignoreCase = true)
        val usd = if (isInverseUsd) vRaw else px * vRaw
        onLiquidation(venue, px, usd, isLongLiq, nowElapsed, nowWall)
    }

    private fun handleOkx(rt: VenueRuntime, raw: String, nowElapsed: Long, nowWall: Long) {
        val root = JSONObject(raw)
        val event = root.optString("event")
        if (event == "error") {
            rt.lastError = root.optString("msg").take(60)
            return
        }
        if (event.isNotEmpty()) return

        val arg = root.optJSONObject("arg") ?: return
        val channel = arg.optString("channel")
        val data = root.optJSONArray("data") ?: return
        val ctVal = config.okxSwapCtValBtc

        when (channel) {
            "trades" -> {
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val px = item.optString("px").toDoubleOrNull() ?: continue
                    val szContracts = item.optString("sz").toDoubleOrNull() ?: continue
                    val qtyBtc = szContracts * ctVal
                    val exTs = item.optString("ts").toLongOrNull() ?: 0L
                    val isBuy = item.optString("side").equals("buy", ignoreCase = true)
                    recordLag(rt, exTs, nowWall)
                    onTrade(Venue.OKX_SWAP, rt, px, qtyBtc, isBuy, nowElapsed, nowWall)
                }
            }
            "books", "books5" -> {
                val first = data.optJSONObject(0) ?: return
                val exTs = first.optString("ts").toLongOrNull() ?: 0L
                recordLag(rt, exTs, nowWall)
                val action = root.optString("action")
                val isSnap = channel == "books5" || action.equals("snapshot", ignoreCase = true)
                onBookUpdate(
                    rt = rt,
                    isSnapshot = isSnap,
                    bidsArr = first.optJSONArray("bids"),
                    asksArr = first.optJSONArray("asks"),
                    qtyMultiplier = ctVal,
                    nowElapsed = nowElapsed,
                    pruneMax = OKX_MAX_LEVELS
                )
            }
            "liquidation-orders" -> {
                for (i in 0 until data.length()) {
                    val obj = data.optJSONObject(i) ?: continue
                    val instId = obj.optString("instId")
                    val instFam = obj.optString("instFamily")
                    if (!instId.startsWith("BTC-USDT") && !instFam.startsWith("BTC-USDT")) continue
                    val details = obj.optJSONArray("details") ?: continue
                    for (j in 0 until details.length()) {
                        val d = details.optJSONObject(j) ?: continue
                        val px = d.optString("bkPx").toDoubleOrNull() ?: continue
                        val szContracts = d.optString("sz").toDoubleOrNull() ?: continue
                        val exTs = d.optString("ts").toLongOrNull() ?: 0L
                        val posSide = d.optString("posSide")
                        val isLongLiq = when {
                            posSide.equals("long", ignoreCase = true) -> true
                            posSide.equals("short", ignoreCase = true) -> false
                            else -> d.optString("side").equals("sell", ignoreCase = true)
                        }
                        recordLag(rt, exTs, nowWall)
                        onLiquidation(Venue.OKX_SWAP, px, px * szContracts * ctVal, isLongLiq, nowElapsed, nowWall)
                    }
                }
            }
        }
    }

    private fun handleCoinbase(rt: VenueRuntime, raw: String, nowElapsed: Long, nowWall: Long) {
        val root = JSONObject(raw)
        if (root.optString("type") != "match") return
        val px = root.optString("price").toDoubleOrNull() ?: return
        val sz = root.optString("size").toDoubleOrNull() ?: return
        // Coinbase reports maker side: "sell" means taker BUY lifted the ask
        val isBuy = root.optString("side").equals("sell", ignoreCase = true)
        val exTs = parseIsoUtcMs(root.optString("time"))
        if (exTs > 0L) recordLag(rt, exTs, nowWall)
        onTrade(Venue.COINBASE_SPOT, rt, px, sz, isBuy, nowElapsed, nowWall)
    }

    private fun handleBitstamp(rt: VenueRuntime, raw: String, nowElapsed: Long, nowWall: Long) {
        val root = JSONObject(raw)
        if (root.optString("event") != "trade") return
        val data = root.optJSONObject("data") ?: return
        val px = data.optDouble("price", Double.NaN).let { if (it.isFinite()) it else data.optString("price").toDoubleOrNull() ?: return }
        val amt = data.optDouble("amount", Double.NaN).let { if (it.isFinite()) it else data.optString("amount").toDoubleOrNull() ?: return }
        val isBuy = data.optInt("type", 0) == 0
        val tsSec = data.optString("timestamp").toLongOrNull() ?: 0L
        if (tsSec > 0L) recordLag(rt, tsSec * 1000L, nowWall)
        onTrade(Venue.BITSTAMP_SPOT, rt, px, amt, isBuy, nowElapsed, nowWall)
    }

    private fun handleDeribit(rt: VenueRuntime, raw: String, nowElapsed: Long, nowWall: Long) {
        val root = JSONObject(raw)
        if (root.optString("method") != "subscription") return
        val data = root.optJSONObject("params")?.optJSONArray("data") ?: return
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val px = item.optDouble("price", Double.NaN)
            val amountUsd = item.optDouble("amount", Double.NaN)
            if (!px.isFinite() || !amountUsd.isFinite() || px <= 0.0 || amountUsd <= 0.0) continue
            val dir = item.optString("direction")
            val isBuy = dir.equals("buy", ignoreCase = true)
            val exTs = item.optLong("timestamp", 0L)
            if (exTs > 0L) recordLag(rt, exTs, nowWall)
            onTrade(Venue.DERIBIT_PERP, rt, px, amountUsd / px, isBuy, nowElapsed, nowWall)
            if (item.optString("liquidation").isNotEmpty()) {
                onLiquidation(Venue.DERIBIT_PERP, px, amountUsd, !isBuy, nowElapsed, nowWall)
            }
        }
    }

    private fun handleBitmex(rt: VenueRuntime, raw: String, nowElapsed: Long, nowWall: Long) {
        val root = JSONObject(raw)
        if (root.optString("action") != "insert") return
        val table = root.optString("table")
        val data = root.optJSONArray("data") ?: return
        when (table) {
            "trade" -> {
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val px = item.optDouble("price", Double.NaN)
                    val usdSize = item.optDouble("size", Double.NaN)
                    if (!px.isFinite() || !usdSize.isFinite() || px <= 0.0 || usdSize <= 0.0) continue
                    val isBuy = item.optString("side").equals("Buy", ignoreCase = true)
                    val exTs = parseIsoUtcMs(item.optString("timestamp"))
                    if (exTs > 0L) recordLag(rt, exTs, nowWall)
                    onTrade(Venue.BITMEX_PERP, rt, px, usdSize / px, isBuy, nowElapsed, nowWall)
                }
            }
            "liquidation" -> {
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val px = item.optDouble("price", Double.NaN)
                    val usdSize = item.optDouble("leavesQty", Double.NaN)
                    if (!px.isFinite() || !usdSize.isFinite() || px <= 0.0 || usdSize <= 0.0) continue
                    val isLongLiq = item.optString("side").equals("Sell", ignoreCase = true)
                    onLiquidation(Venue.BITMEX_PERP, px, usdSize, isLongLiq, nowElapsed, nowWall)
                }
            }
        }
    }

    private fun onTrade(
        venue: Venue,
        rt: VenueRuntime,
        price: Double,
        qtyBtc: Double,
        isBuy: Boolean,
        nowElapsed: Long,
        nowWall: Long
    ) {
        if (price <= 0.0 || qtyBtc <= 0.0) return
        val usd = price * qtyBtc
        val signedUsd = if (isBuy) usd else -usd

        synchronized(lock) {
            rt.lastPrice = price
            rt.lastTradeElapsedMs = nowElapsed
            rt.cvd += signedUsd
            cvdTotal += signedUsd
            trades.addLast(TradeRec(nowElapsed, venue, price, usd, isBuy))
            trimTrades(nowElapsed)

            if (usd >= TAPE_TRADE_FLOOR_USD) {
                recentTape.addLast(TapeItem(nowWall, venue.key, price, usd, isBuy, isLiq = false))
                while (recentTape.size > MAX_TAPE_TRADES) recentTape.removeFirst()
            }

            cvdHistory.addLast(PointRec(nowElapsed, cvdTotal))
            trimHistory(cvdHistory, nowElapsed, HISTORY_RETENTION_MS)

            val effSettle = pickEffectiveSettleVenue(nowElapsed, config)
            activeSettleVenue = effSettle

            val secEpoch = nowWall / 1000L
            val sec5Epoch = (secEpoch / 5L) * 5L

            // Accumulate aggregated multi-venue volume + CVD into active 1s & 5s chart bars
            val b1 = curBar1s
            if (b1 != null && b1.secEpoch == secEpoch) {
                curBar1s = b1.copy(
                    aggBuyUsd = b1.aggBuyUsd + if (isBuy) usd else 0.0,
                    aggSellUsd = b1.aggSellUsd + if (!isBuy) usd else 0.0,
                    prints = b1.prints + 1,
                    cvdClose = cvdTotal
                )
            }
            val b5 = curBar5s
            if (b5 != null && b5.secEpoch == sec5Epoch) {
                curBar5s = b5.copy(
                    aggBuyUsd = b5.aggBuyUsd + if (isBuy) usd else 0.0,
                    aggSellUsd = b5.aggSellUsd + if (!isBuy) usd else 0.0,
                    prints = b5.prints + 1,
                    cvdClose = cvdTotal
                )
            }

            if (venue == effSettle) {
                settlePxHistory.addLast(PointRec(nowElapsed, price))
                trimHistory(settlePxHistory, nowElapsed, HISTORY_RETENTION_MS)

                // Existing Candle1s (pure settle-venue shape for PaperFormulaLab)
                val c = curCandle
                if (c == null || c.secEpoch != secEpoch) {
                    if (c != null) prevCandle = c
                    curCandle = Candle1s(
                        secEpoch = secEpoch,
                        open = price,
                        high = price,
                        low = price,
                        close = price,
                        buyUsd = if (isBuy) usd else 0.0,
                        sellUsd = if (!isBuy) usd else 0.0,
                        prints = 1
                    )
                } else {
                    curCandle = c.copy(
                        high = max(c.high, price),
                        low = min(c.low, price),
                        close = price,
                        buyUsd = c.buyUsd + if (isBuy) usd else 0.0,
                        sellUsd = c.sellUsd + if (!isBuy) usd else 0.0,
                        prints = c.prints + 1
                    )
                }

                // Upgraded 1s OHLCV bar (settle OHLC + aggregated multi-venue volume + CVD)
                val ob1 = curBar1s
                if (ob1 == null || ob1.secEpoch != secEpoch) {
                    if (ob1 != null) {
                        bars1sHist.addLast(ob1)
                        while (bars1sHist.size > MAX_BARS_1S) bars1sHist.removeFirst()
                        cvd1sHist.addLast(CvdSecPoint(ob1.secEpoch, ob1.cvdClose))
                        while (cvd1sHist.size > MAX_BARS_1S) cvd1sHist.removeFirst()
                    }
                    curBar1s = OhlcvBar(
                        secEpoch = secEpoch,
                        open = price,
                        high = price,
                        low = price,
                        close = price,
                        aggBuyUsd = if (isBuy) usd else 0.0,
                        aggSellUsd = if (!isBuy) usd else 0.0,
                        prints = 1,
                        cvdClose = cvdTotal
                    )
                } else {
                    curBar1s = ob1.copy(
                        high = max(ob1.high, price),
                        low = min(ob1.low, price),
                        close = price,
                        cvdClose = cvdTotal
                    )
                }

                // Upgraded 5s OHLCV bar
                val ob5 = curBar5s
                if (ob5 == null || ob5.secEpoch != sec5Epoch) {
                    if (ob5 != null) {
                        prevBar5s = ob5
                        bars5sHist.addLast(ob5)
                        while (bars5sHist.size > MAX_BARS_5S) bars5sHist.removeFirst()
                    }
                    curBar5s = OhlcvBar(
                        secEpoch = sec5Epoch,
                        open = price,
                        high = price,
                        low = price,
                        close = price,
                        aggBuyUsd = if (isBuy) usd else 0.0,
                        aggSellUsd = if (!isBuy) usd else 0.0,
                        prints = 1,
                        cvdClose = cvdTotal
                    )
                } else {
                    curBar5s = ob5.copy(
                        high = max(ob5.high, price),
                        low = min(ob5.low, price),
                        close = price,
                        cvdClose = cvdTotal
                    )
                }
            }
        }
    }

    private fun onLiquidation(
        venue: Venue,
        price: Double,
        usd: Double,
        isLongLiq: Boolean,
        nowElapsed: Long,
        nowWall: Long
    ) {
        if (price <= 0.0 || usd <= 0.0) return
        synchronized(lock) {
            liqs.addLast(LiqRec(nowElapsed, venue, price, usd, isLongLiq))
            trimLiqs(nowElapsed)

            if (usd >= TAPE_LIQ_FLOOR_USD) {
                // Long liq -> forced sell (isBuy=false); Short liq -> forced buy (isBuy=true)
                recentLiqTape.addLast(TapeItem(nowWall, venue.key, price, usd, isBuy = !isLongLiq, isLiq = true))
                while (recentLiqTape.size > MAX_TAPE_LIQS) recentLiqTape.removeFirst()
            }
        }
    }

    private fun onBookUpdate(
        rt: VenueRuntime,
        isSnapshot: Boolean,
        bidsArr: JSONArray?,
        asksArr: JSONArray?,
        qtyMultiplier: Double,
        nowElapsed: Long,
        pruneMax: Int
    ) {
        val cfg = config
        val wallMin = cfg.wallThresholdUsd

        synchronized(lock) {
            val hadPrevBook = rt.prevBidUsd.isNotEmpty() || rt.prevAskUsd.isNotEmpty()
            rt.prevBidUsd.clear()
            rt.prevAskUsd.clear()
            var count = 0
            for ((p, q) in rt.bids) {
                rt.prevBidUsd[p] = p * q
                if (++count >= 25) break
            }
            count = 0
            for ((p, q) in rt.asks) {
                rt.prevAskUsd[p] = p * q
                if (++count >= 25) break
            }

            if (isSnapshot) {
                if (bidsArr != null) rt.bids.clear()
                if (asksArr != null) rt.asks.clear()
            }
            if (bidsArr != null) applyBookSide(rt.bids, bidsArr, qtyMultiplier)
            if (asksArr != null) applyBookSide(rt.asks, asksArr, qtyMultiplier)

            if (pruneMax > 0) {
                pruneSide(rt.bids, pruneMax)
                pruneSide(rt.asks, pruneMax)
            }

            val bestBid = rt.bids.firstEntry()?.key ?: 0.0
            val bestAsk = rt.asks.firstEntry()?.key ?: 0.0
            val mid = if (bestBid > 0.0 && bestAsk > 0.0) (bestBid + bestAsk) * 0.5 else 0.0
            if (mid <= 0.0) return

            if (hadPrevBook || rt.prevBidUsd.isNotEmpty() || rt.prevAskUsd.isNotEmpty()) {
                val band = mid * 0.0015
                detectWallActivity(rt.venue, true, rt.prevBidUsd, rt.bids, mid, band, wallMin, nowElapsed)
                detectWallActivity(rt.venue, false, rt.prevAskUsd, rt.asks, mid, band, wallMin, nowElapsed)
                trimWallEvents(nowElapsed)
            }
        }
    }

    private fun applyBookSide(map: TreeMap<Double, Double>, arr: JSONArray, qtyMul: Double) {
        for (i in 0 until arr.length()) {
            val lvl = arr.optJSONArray(i) ?: continue
            if (lvl.length() < 2) continue
            val p = lvl.optString(0).toDoubleOrNull() ?: continue
            val q = (lvl.optString(1).toDoubleOrNull() ?: continue) * qtyMul
            if (p <= 0.0) continue
            if (q <= 0.0) map.remove(p) else map[p] = q
        }
    }

    private fun pruneSide(map: TreeMap<Double, Double>, maxLevels: Int) {
        while (map.size > maxLevels) {
            val lastKey = map.lastKey() ?: break
            map.remove(lastKey)
        }
    }

    private fun detectWallActivity(
        venue: Venue,
        isBid: Boolean,
        prevMap: Map<Double, Double>,
        currBook: TreeMap<Double, Double>,
        mid: Double,
        band: Double,
        wallMin: Double,
        nowElapsed: Long
    ) {
        // 1) Detect resting walls pulled (spoof) vs filled (executed)
        for ((p, prevUsd) in prevMap) {
            if (prevUsd < wallMin) continue
            if (abs(p - mid) > band) continue
            val newUsd = (currBook[p] ?: 0.0) * p
            if (newUsd >= prevUsd * 0.40) continue
            val droppedUsd = prevUsd - newUsd

            var filledUsd = 0.0
            for (t in trades) {
                if (nowElapsed - t.elapsedMs > 450L) continue
                if (t.venue != venue) continue
                if (isBid && t.isBuy) continue
                if (!isBid && !t.isBuy) continue
                if (abs(t.price - p) <= 15.0) filledUsd += t.usd
            }
            val effFilled = min(droppedUsd, filledUsd)
            if (effFilled >= wallMin * 0.25) {
                wallEvents.addLast(WallEventRec(nowElapsed, venue, isBid, effFilled, WALL_FILL))
            }
            val spoofUsd = droppedUsd - filledUsd
            if (spoofUsd >= wallMin * 0.5) {
                wallEvents.addLast(WallEventRec(nowElapsed, venue, isBid, spoofUsd, WALL_PULL))
            }
        }

        // 2) Detect newly placed resting limit walls inside the active band
        var checked = 0
        for ((p, q) in currBook) {
            if (++checked > 25) break
            if (abs(p - mid) > band) continue
            val newUsd = p * q
            if (newUsd < wallMin) continue
            val prevUsd = prevMap[p] ?: 0.0
            val addedUsd = newUsd - prevUsd
            if (addedUsd >= wallMin * 0.5 && prevUsd < newUsd * 0.45) {
                wallEvents.addLast(WallEventRec(nowElapsed, venue, isBid, addedUsd, WALL_ADD))
            }
        }
    }

    private fun summarizeBook(rt: VenueRuntime): BookSummary {
        val bbEntry = rt.bids.firstEntry()
        val baEntry = rt.asks.firstEntry()
        val bestBid = bbEntry?.key ?: 0.0
        val bestAsk = baEntry?.key ?: 0.0
        val bestBidQty = bbEntry?.value ?: 0.0
        val bestAskQty = baEntry?.value ?: 0.0
        val spread = if (bestBid > 0.0 && bestAsk > 0.0) bestAsk - bestBid else 0.0
        val micro = if (bestBid > 0.0 && bestAsk > 0.0 && (bestBidQty + bestAskQty) > 0.0) {
            (bestAsk * bestBidQty + bestBid * bestAskQty) / (bestBidQty + bestAskQty)
        } else 0.0

        var bidUsd = 0.0
        var bidWallPx = 0.0
        var bidWallUsd = 0.0
        var n = 0
        for ((p, q) in rt.bids) {
            val u = p * q
            bidUsd += u
            if (u > bidWallUsd) { bidWallUsd = u; bidWallPx = p }
            if (++n >= 20) break
        }
        var askUsd = 0.0
        var askWallPx = 0.0
        var askWallUsd = 0.0
        n = 0
        for ((p, q) in rt.asks) {
            val u = p * q
            askUsd += u
            if (u > askWallUsd) { askWallUsd = u; askWallPx = p }
            if (++n >= 20) break
        }
        val denom = bidUsd + askUsd
        val obi = if (denom > 0.0) (bidUsd - askUsd) / denom else 0.0
        return BookSummary(bestBid, bestAsk, spread, micro, obi, bidUsd, askUsd, bidWallPx, bidWallUsd, askWallPx, askWallUsd)
    }

    private fun buildSnapshot(): MarketSnapshot {
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val cfg = config

        val vPrices = LinkedHashMap<String, Double>()
        val vConn = LinkedHashMap<String, Boolean>()
        val vSil = LinkedHashMap<String, Long>()
        val vLag = LinkedHashMap<String, Long>()
        val vErr = LinkedHashMap<String, String>()
        val cvdByV = LinkedHashMap<String, Double>()
        val vObi = LinkedHashMap<String, Double>()

        var coreConnectedCount = 0
        var extraConnectedCount = 0
        var maxCoreLag = 0L
        var anyMaxLag = 0L
        var buy500 = 0.0
        var sell500 = 0.0
        var buy1500 = 0.0
        var sell1500 = 0.0
        var bp1500 = 0
        var sp1500 = 0
        var bigB1500 = 0.0
        var bigS1500 = 0.0
        var prints3s = 0
        var liqL5 = 0.0
        var liqS5 = 0.0
        var liqN5 = 0
        var pullB2 = 0.0
        var pullA2 = 0.0
        var addB2 = 0.0
        var addA2 = 0.0
        var fillB2 = 0.0
        var fillA2 = 0.0
        val cvdSnap: Double
        val dCvd3: Double
        val dCvd5: Double
        val dCvd10: Double
        val dCvd30: Double
        val mv1: Double
        val mv3: Double
        val mv5: Double
        val mv10: Double
        val settlePx: Double
        val effSettleVenue: Venue
        val primaryBook: BookSummary
        val cNow: Candle1s?
        val cPrev: Candle1s?
        val b5Now: OhlcvBar?
        val b5Prev: OhlcvBar?
        val ofiZ: Double
        val topTape = ArrayList<TapeItem>(3)
        val topLiq = ArrayList<TapeItem>(2)

        synchronized(lock) {
            trimTrades(nowElapsed)
            trimLiqs(nowElapsed)
            trimWallEvents(nowElapsed)
            trimHistory(cvdHistory, nowElapsed, HISTORY_RETENTION_MS)
            trimHistory(settlePxHistory, nowElapsed, HISTORY_RETENTION_MS)

            for (v in Venue.values()) {
                val rt = runtimes.getValue(v)
                if (!v.hasBook && !cfg.enableExtraVenues && !rt.connected && rt.lastPrice <= 0.0) continue
                vPrices[v.key] = rt.lastPrice
                vConn[v.key] = rt.connected
                val sil = if (rt.lastRecvElapsedMs > 0L) nowElapsed - rt.lastRecvElapsedMs else 99_999L
                vSil[v.key] = sil
                vLag[v.key] = rt.lastAdjustedLagMs
                vErr[v.key] = rt.lastError
                cvdByV[v.key] = rt.cvd

                if (v.hasBook) {
                    if (rt.bids.isNotEmpty() && rt.asks.isNotEmpty()) {
                        vObi[v.key] = summarizeBook(rt).obi20
                    }
                    if (rt.connected && sil <= cfg.maxSilenceMs) coreConnectedCount++
                    if (rt.connected && rt.lastAdjustedLagMs > maxCoreLag) maxCoreLag = rt.lastAdjustedLagMs
                } else {
                    if (rt.connected && sil <= cfg.maxSilenceMs * 4) extraConnectedCount++
                }
                if (rt.connected && rt.lastAdjustedLagMs > anyMaxLag) anyMaxLag = rt.lastAdjustedLagMs
            }

            effSettleVenue = pickEffectiveSettleVenue(nowElapsed, cfg)
            activeSettleVenue = effSettleVenue
            val settleRt = runtimes.getValue(effSettleVenue)
            settlePx = settleRt.lastPrice
            primaryBook = summarizeBook(settleRt)
            cvdSnap = cvdTotal
            cNow = curCandle
            cPrev = prevCandle
            b5Now = curBar5s
            b5Prev = prevBar5s

            for (t in trades) {
                val age = nowElapsed - t.elapsedMs
                if (age <= 3_000L) prints3s++
                if (age <= 1_500L) {
                    if (t.isBuy) {
                        buy1500 += t.usd
                        bp1500++
                        if (t.usd >= cfg.bigTradeUsd) bigB1500 += t.usd
                    } else {
                        sell1500 += t.usd
                        sp1500++
                        if (t.usd >= cfg.bigTradeUsd) bigS1500 += t.usd
                    }
                }
                if (age <= 500L) {
                    if (t.isBuy) buy500 += t.usd else sell500 += t.usd
                }
            }

            for (l in liqs) {
                if (nowElapsed - l.elapsedMs <= 5_000L) {
                    liqN5++
                    if (l.isLongLiq) liqL5 += l.usd else liqS5 += l.usd
                }
            }

            for (w in wallEvents) {
                if (nowElapsed - w.elapsedMs <= 2_000L) {
                    when (w.kind) {
                        WALL_PULL -> if (w.isBid) pullB2 += w.usd else pullA2 += w.usd
                        WALL_ADD -> if (w.isBid) addB2 += w.usd else addA2 += w.usd
                        WALL_FILL -> if (w.isBid) fillB2 += w.usd else fillA2 += w.usd
                    }
                }
            }

            var iter = recentTape.descendingIterator()
            while (iter.hasNext() && topTape.size < 3) {
                val item = iter.next()
                if (item.usd >= cfg.tapeMinUsd) topTape.add(item)
            }
            iter = recentLiqTape.descendingIterator()
            while (iter.hasNext() && topLiq.size < 2) {
                val item = iter.next()
                if (item.usd >= cfg.liqMinUsd) topLiq.add(item)
            }

            dCvd3 = deltaSince(cvdHistory, cvdSnap, nowElapsed, 3_000L)
            dCvd5 = deltaSince(cvdHistory, cvdSnap, nowElapsed, 5_000L)
            dCvd10 = deltaSince(cvdHistory, cvdSnap, nowElapsed, 10_000L)
            dCvd30 = deltaSince(cvdHistory, cvdSnap, nowElapsed, 30_000L)

            mv1 = deltaSince(settlePxHistory, settlePx, nowElapsed, 1_000L)
            mv3 = deltaSince(settlePxHistory, settlePx, nowElapsed, 3_000L)
            mv5 = deltaSince(settlePxHistory, settlePx, nowElapsed, 5_000L)
            mv10 = deltaSince(settlePxHistory, settlePx, nowElapsed, 10_000L)

            val ofiNow = (buy1500 - sell1500)
            ofiHistory.addLast(PointRec(nowElapsed, ofiNow))
            trimHistory(ofiHistory, nowElapsed, OFI_RETENTION_MS)
            ofiZ = computeZScore(ofiHistory, ofiNow)
        }

        val eff3 = if (abs(dCvd3) > 1_000.0) mv3 / (abs(dCvd3) / 100_000.0) else 0.0

        val absorption = when {
            dCvd5 >= cfg.absorptionCvdUsd5s && mv5 <= cfg.absorptionMaxPriceMoveUsd -> "BULL_ABSORB"
            dCvd5 <= -cfg.absorptionCvdUsd5s && mv5 >= -cfg.absorptionMaxPriceMoveUsd -> "BEAR_ABSORB"
            else -> "NONE"
        }

        val fakeout = when {
            mv3 >= cfg.fakeoutPopUsd3s && sell1500 >= cfg.fakeoutClusterUsd1500ms -> "FAKE_UP_INTO_SELL"
            mv3 <= -cfg.fakeoutPopUsd3s && buy1500 >= cfg.fakeoutClusterUsd1500ms -> "FAKE_DOWN_INTO_BUY"
            else -> "NONE"
        }

        val bfPx = vPrices[Venue.BINANCE_FUT.key] ?: 0.0
        val bsPx = vPrices[Venue.BINANCE_SPOT.key] ?: 0.0
        val spotPerpBasis = if (bfPx > 0.0 && bsPx > 0.0) bfPx - bsPx else 0.0

        val activeCorePrices = listOf(
            vPrices[Venue.BINANCE_FUT.key] ?: 0.0,
            vPrices[Venue.BINANCE_SPOT.key] ?: 0.0,
            vPrices[Venue.BYBIT_LIN.key] ?: 0.0,
            vPrices[Venue.OKX_SWAP.key] ?: 0.0
        ).filter { it > 0.0 }
        val leadLagSpread = if (activeCorePrices.size >= 2) {
            (activeCorePrices.maxOrNull() ?: 0.0) - (activeCorePrices.minOrNull() ?: 0.0)
        } else 0.0

        val settleRt = runtimes.getValue(effSettleVenue)
        val settleSil = vSil[effSettleVenue.key] ?: 99_999L
        val totalConn = coreConnectedCount + extraConnectedCount
        val invalidReason = when {
            !settleRt.connected -> "SETTLE_DISCONNECTED"
            settlePx <= 0.0 -> "NO_SETTLE_PRICE"
            settleSil > cfg.maxSilenceMs -> "SETTLE_STALE_${settleSil}ms"
            totalConn < 2 -> "TOO_FEW_VENUES_$totalConn"
            settleRt.lastAdjustedLagMs > cfg.maxLagSpikeMs -> "SETTLE_LAG_${settleRt.lastAdjustedLagMs}ms"
            else -> ""
        }

        val maxLag = if (coreConnectedCount > 0) maxCoreLag else anyMaxLag

        return MarketSnapshot(
            tsMs = nowWall,
            settleVenue = effSettleVenue.key,
            settlePrice = settlePx,
            venuePrices = vPrices,
            venueConnected = vConn,
            venueSilenceMs = vSil,
            venueLagMs = vLag,
            venueErrors = vErr,
            feedValid = invalidReason.isEmpty(),
            invalidReason = invalidReason,
            maxLagMs = maxLag,
            cvdTotal = cvdSnap,
            cvdByVenue = cvdByV,
            cvdDelta3s = dCvd3,
            cvdDelta5s = dCvd5,
            cvdDelta10s = dCvd10,
            cvdDelta30s = dCvd30,
            buyBurst500 = buy500,
            sellBurst500 = sell500,
            buyBurst1500 = buy1500,
            sellBurst1500 = sell1500,
            buyPrints1500 = bp1500,
            sellPrints1500 = sp1500,
            bigBuyUsd1500 = bigB1500,
            bigSellUsd1500 = bigS1500,
            printsPerSec = prints3s / 3.0,
            liqLongUsd5s = liqL5,
            liqShortUsd5s = liqS5,
            liqCount5s = liqN5,
            wallPulledBidUsd2s = pullB2,
            wallPulledAskUsd2s = pullA2,
            priceMove1s = mv1,
            priceMove3s = mv3,
            priceMove5s = mv5,
            priceMove10s = mv10,
            pricePer100kCvd3s = eff3,
            absorptionFlag = absorption,
            fakeoutFlag = fakeout,
            spotPerpBasis = spotPerpBasis,
            leadLagSpread = leadLagSpread,
            ofiZScore = ofiZ,
            primaryBook = primaryBook,
            venueObi = vObi,
            activeCandle = cNow,
            prevCandle = cPrev,
            wallAddedBidUsd2s = addB2,
            wallAddedAskUsd2s = addA2,
            wallFilledBidUsd2s = fillB2,
            wallFilledAskUsd2s = fillA2,
            activeCandle5s = b5Now,
            prevCandle5s = b5Prev,
            extraVenuesConnected = extraConnectedCount,
            tapeTop = topTape,
            liqTop = topLiq,
            tapeMinUsd = cfg.tapeMinUsd,
            liqMinUsd = cfg.liqMinUsd
        )
    }

    private fun deltaSince(q: ArrayDeque<PointRec>, currentVal: Double, nowElapsed: Long, windowMs: Long): Double {
        if (q.isEmpty() || (currentVal == 0.0 && q.peekFirst()?.value == 0.0)) return 0.0
        val target = nowElapsed - windowMs
        var baseline = q.peekFirst()?.value ?: return 0.0
        for (pt in q) {
            baseline = pt.value
            if (pt.elapsedMs >= target) break
        }
        return currentVal - baseline
    }

    private fun computeZScore(q: ArrayDeque<PointRec>, current: Double): Double {
        if (q.size < 20) return 0.0
        var sum = 0.0
        for (pt in q) sum += pt.value
        val mean = sum / q.size
        var sq = 0.0
        for (pt in q) {
            val d = pt.value - mean
            sq += d * d
        }
        val std = sqrt(sq / q.size)
        return if (std > 1.0) (current - mean) / std else 0.0
    }

    private fun trimTrades(nowElapsed: Long) {
        while (trades.isNotEmpty() && nowElapsed - trades.peekFirst()!!.elapsedMs > TRADE_RETENTION_MS) {
            trades.removeFirst()
        }
    }

    private fun trimLiqs(nowElapsed: Long) {
        while (liqs.isNotEmpty() && nowElapsed - liqs.peekFirst()!!.elapsedMs > LIQ_RETENTION_MS) {
            liqs.removeFirst()
        }
    }

    private fun trimWallEvents(nowElapsed: Long) {
        while (wallEvents.isNotEmpty() && nowElapsed - wallEvents.peekFirst()!!.elapsedMs > WALL_RETENTION_MS) {
            wallEvents.removeFirst()
        }
    }

    private fun trimHistory(q: ArrayDeque<PointRec>, nowElapsed: Long, maxAgeMs: Long) {
        while (q.isNotEmpty() && nowElapsed - q.peekFirst()!!.elapsedMs > maxAgeMs) {
            q.removeFirst()
        }
    }
}
