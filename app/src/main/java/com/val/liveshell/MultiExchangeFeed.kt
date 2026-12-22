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
import java.util.ArrayDeque
import java.util.Collections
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
 * VAL OS — predik-lab native 4-venue market microstructure stream.
 * Venues: Binance Futures, Binance Spot, Bybit Linear, OKX Swap.
 * Public read-only WebSockets only (no API keys, no order execution).
 *
 * Emits a MarketSnapshot every 250ms (4 snapshots/sec) to listeners.
 * Includes automatic settle-venue fallback if primary venue has no live price.
 */
class MultiExchangeFeed(
    private val listener: Listener
) {
    interface Listener {
        fun onSnapshot(snapshot: MarketSnapshot)
        fun onVenueState(venue: String, connected: Boolean, detail: String)
    }

    enum class Venue(val key: String) {
        BINANCE_FUT("bf"),
        BINANCE_SPOT("bs"),
        BYBIT_LIN("bb"),
        OKX_SWAP("okx");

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
        val okxSwapCtValBtc: Double = 0.01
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
        val prevCandle: Candle1s?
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

    private data class PullRec(
        val elapsedMs: Long,
        val venue: Venue,
        val isBid: Boolean,
        val usd: Double
    )

    private data class PointRec(
        val elapsedMs: Long,
        val value: Double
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

        private const val EMIT_INTERVAL_MS = 250L
        private const val HEARTBEAT_INTERVAL_SEC = 20L
        private const val TRADE_RETENTION_MS = 10_000L
        private const val LIQ_RETENTION_MS = 10_000L
        private const val PULL_RETENTION_MS = 3_000L
        private const val HISTORY_RETENTION_MS = 35_000L
        private const val OFI_RETENTION_MS = 60_000L
        private const val OKX_MAX_LEVELS = 60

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
    private val pulls = ArrayDeque<PullRec>()
    private val settlePxHistory = ArrayDeque<PointRec>()
    private val cvdHistory = ArrayDeque<PointRec>()
    private val ofiHistory = ArrayDeque<PointRec>()
    private var cvdTotal: Double = 0.0
    private var curCandle: Candle1s? = null
    private var prevCandle: Candle1s? = null
    @Volatile private var activeSettleVenue: Venue = Venue.BINANCE_FUT

    fun isRunning(): Boolean = running.get()

    fun updateConfig(newConfig: FeedConfig) {
        config = newConfig
        activeSettleVenue = newConfig.settleVenue
    }

    fun getConfig(): FeedConfig = config

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "VAL-MarketExec").apply { isDaemon = true }
        }
        scheduler = exec

        Venue.values().forEach { connectVenue(it) }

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
        runtimes.values.forEach { rt ->
            rt.reconnectFuture?.cancel(false)
            rt.reconnectFuture = null
            rt.connected = false
            try {
                rt.socket?.close(1000, "predik-lab pause")
            } catch (_: Throwable) {
            }
            rt.socket = null
        }
        scheduler?.shutdownNow()
        scheduler = null
    }

    fun resetSessionCounters() {
        synchronized(lock) {
            trades.clear()
            liqs.clear()
            pulls.clear()
            settlePxHistory.clear()
            cvdHistory.clear()
            ofiHistory.clear()
            cvdTotal = 0.0
            curCandle = null
            prevCandle = null
            runtimes.values.forEach { it.cvd = 0.0 }
        }
    }

    private fun pickEffectiveSettleVenue(nowElapsed: Long, cfg: FeedConfig): Venue {
        val preferred = runtimes.getValue(cfg.settleVenue)
        val prefSil = if (preferred.lastTradeElapsedMs > 0L) nowElapsed - preferred.lastTradeElapsedMs else 99_999L
        if (preferred.connected && preferred.lastPrice > 0.0 && prefSil <= cfg.maxSilenceMs * 2) {
            return cfg.settleVenue
        }
        val fallbackOrder = listOf(cfg.settleVenue, Venue.BINANCE_SPOT, Venue.BYBIT_LIN, Venue.OKX_SWAP, Venue.BINANCE_FUT)
            .distinct()
        for (v in fallbackOrder) {
            val rt = runtimes.getValue(v)
            val sil = if (rt.lastTradeElapsedMs > 0L) nowElapsed - rt.lastTradeElapsedMs else 99_999L
            if (rt.connected && rt.lastPrice > 0.0 && sil <= cfg.maxSilenceMs * 4) {
                return v
            }
        }
        for (v in fallbackOrder) {
            val rt = runtimes.getValue(v)
            if (rt.lastPrice > 0.0) return v
        }
        return cfg.settleVenue
    }

    private fun connectVenue(venue: Venue) {
        if (!running.get()) return
        val rt = runtimes.getValue(venue)
        val url = when (venue) {
            Venue.BINANCE_FUT -> URL_BINANCE_FUT
            Venue.BINANCE_SPOT -> URL_BINANCE_SPOT
            Venue.BYBIT_LIN -> URL_BYBIT_LIN
            Venue.OKX_SWAP -> URL_OKX_PUB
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
        val exec = scheduler ?: return
        val attempt = min(rt.reconnectAttempt + 1, 6)
        rt.reconnectAttempt = attempt
        val delayMs = min(15_000L, 500L shl attempt)
        rt.reconnectFuture?.cancel(false)
        rt.reconnectFuture = exec.schedule({
            if (running.get()) connectVenue(venue)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun sendAppHeartbeats() {
        val bb = runtimes.getValue(Venue.BYBIT_LIN)
        if (bb.connected) {
            try { bb.socket?.send("""{"op":"ping"}""") } catch (_: Throwable) {}
        }
        val okx = runtimes.getValue(Venue.OKX_SWAP)
        if (okx.connected) {
            try { okx.socket?.send("ping") } catch (_: Throwable) {}
        }
    }

    private fun createSocketListener(venue: Venue, rt: VenueRuntime): WebSocketListener =
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                rt.connected = true
                rt.reconnectAttempt = 0
                rt.lastError = ""
                rt.lastRecvElapsedMs = SystemClock.elapsedRealtime()
                when (venue) {
                    Venue.BYBIT_LIN -> {
                        val sub = """{"op":"subscribe","args":["publicTrade.BTCUSDT","orderbook.50.BTCUSDT","allLiquidation.BTCUSDT"]}"""
                        webSocket.send(sub)
                    }
                    Venue.OKX_SWAP -> {
                        val sub = """{"op":"subscribe","args":[{"channel":"trades","instId":"BTC-USDT-SWAP"},{"channel":"books","instId":"BTC-USDT-SWAP"},{"channel":"liquidation-orders","instType":"SWAP"}]}"""
                        webSocket.send(sub)
                    }
                    else -> Unit
                }
                listener.onVenueState(venue.key, true, "connected")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val nowElapsed = SystemClock.elapsedRealtime()
                val nowWall = System.currentTimeMillis()
                rt.lastRecvElapsedMs = nowElapsed
                try {
                    when (venue) {
                        Venue.BINANCE_FUT, Venue.BINANCE_SPOT ->
                            handleBinance(venue, rt, text, nowElapsed, nowWall)
                        Venue.BYBIT_LIN ->
                            handleBybit(rt, text, nowElapsed, nowWall)
                        Venue.OKX_SWAP ->
                            handleOkx(rt, text, nowElapsed, nowWall)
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
        nowWall: Long
    ) {
        val root = JSONObject(raw)
        val stream = root.optString("stream")
        val data = root.optJSONObject("data") ?: root
        when {
            stream.contains("@aggTrade") || data.optString("e") == "aggTrade" -> {
                val px = data.optString("p").toDoubleOrNull() ?: return
                val qty = data.optString("q").toDoubleOrNull() ?: return
                val exTs = data.optLong("T", data.optLong("E", 0L))
                val isBuy = !data.optBoolean("m", false)
                recordLag(rt, exTs, nowWall)
                onTrade(venue, rt, px, qty, isBuy, nowElapsed, nowWall)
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
                val qty = o.optString("q").toDoubleOrNull() ?: return
                val exTs = o.optLong("T", data.optLong("E", 0L))
                val isLongLiq = o.optString("S").equals("SELL", ignoreCase = true)
                recordLag(rt, exTs, nowWall)
                onLiquidation(venue, px, px * qty, isLongLiq, nowElapsed)
            }
        }
    }

    private fun handleBybit(rt: VenueRuntime, raw: String, nowElapsed: Long, nowWall: Long) {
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
                    val qty = item.optString("v").toDoubleOrNull() ?: continue
                    val isBuy = item.optString("S").equals("Buy", ignoreCase = true)
                    onTrade(Venue.BYBIT_LIN, rt, px, qty, isBuy, nowElapsed, nowWall)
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
                        parseBybitLiqItem(arr.optJSONObject(i), nowElapsed)
                    }
                } else {
                    parseBybitLiqItem(root.optJSONObject("data"), nowElapsed)
                }
            }
        }
    }

    private fun parseBybitLiqItem(item: JSONObject?, nowElapsed: Long) {
        if (item == null) return
        val px = item.optString("p", item.optString("price")).toDoubleOrNull() ?: return
        val qty = item.optString("v", item.optString("size")).toDoubleOrNull() ?: return
        val side = item.optString("S", item.optString("side"))
        val isLongLiq = side.equals("Sell", ignoreCase = true)
        onLiquidation(Venue.BYBIT_LIN, px, px * qty, isLongLiq, nowElapsed)
    }

    private fun handleOkx(rt: VenueRuntime, raw: String, nowElapsed: Long, nowWall: Long) {
        if (raw == "pong") return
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
                        onLiquidation(Venue.OKX_SWAP, px, px * szContracts * ctVal, isLongLiq, nowElapsed)
                    }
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

            cvdHistory.addLast(PointRec(nowElapsed, cvdTotal))
            trimHistory(cvdHistory, nowElapsed, HISTORY_RETENTION_MS)

            val effSettle = pickEffectiveSettleVenue(nowElapsed, config)
            activeSettleVenue = effSettle

            if (venue == effSettle) {
                settlePxHistory.addLast(PointRec(nowElapsed, price))
                trimHistory(settlePxHistory, nowElapsed, HISTORY_RETENTION_MS)
                val secEpoch = nowWall / 1000L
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
            }
        }
    }

    private fun onLiquidation(
        venue: Venue,
        price: Double,
        usd: Double,
        isLongLiq: Boolean,
        nowElapsed: Long
    ) {
        if (price <= 0.0 || usd <= 0.0) return
        synchronized(lock) {
            liqs.addLast(LiqRec(nowElapsed, venue, price, usd, isLongLiq))
            trimLiqs(nowElapsed)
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

            val band = mid * 0.0015
            detectWallPull(rt.venue, true, rt.prevBidUsd, rt.bids, mid, band, wallMin, nowElapsed)
            detectWallPull(rt.venue, false, rt.prevAskUsd, rt.asks, mid, band, wallMin, nowElapsed)
            trimPulls(nowElapsed)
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

    private fun detectWallPull(
        venue: Venue,
        isBid: Boolean,
        prevMap: Map<Double, Double>,
        currBook: TreeMap<Double, Double>,
        mid: Double,
        band: Double,
        wallMin: Double,
        nowElapsed: Long
    ) {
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
            val spoofUsd = droppedUsd - filledUsd
            if (spoofUsd >= wallMin * 0.5) {
                pulls.addLast(PullRec(nowElapsed, venue, isBid, spoofUsd))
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

        var connectedCount = 0
        var maxLag = 0L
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
        val ofiZ: Double

        synchronized(lock) {
            trimTrades(nowElapsed)
            trimLiqs(nowElapsed)
            trimPulls(nowElapsed)
            trimHistory(cvdHistory, nowElapsed, HISTORY_RETENTION_MS)
            trimHistory(settlePxHistory, nowElapsed, HISTORY_RETENTION_MS)

            for (v in Venue.values()) {
                val rt = runtimes.getValue(v)
                vPrices[v.key] = rt.lastPrice
                vConn[v.key] = rt.connected
                val sil = if (rt.lastRecvElapsedMs > 0L) nowElapsed - rt.lastRecvElapsedMs else 99_999L
                vSil[v.key] = sil
                vLag[v.key] = rt.lastAdjustedLagMs
                vErr[v.key] = rt.lastError
                cvdByV[v.key] = rt.cvd
                val b = summarizeBook(rt)
                vObi[v.key] = b.obi20
                if (rt.connected && sil <= cfg.maxSilenceMs) connectedCount++
                if (rt.lastAdjustedLagMs > maxLag) maxLag = rt.lastAdjustedLagMs
            }

            effSettleVenue = pickEffectiveSettleVenue(nowElapsed, cfg)
            activeSettleVenue = effSettleVenue
            val settleRt = runtimes.getValue(effSettleVenue)
            settlePx = settleRt.lastPrice
            primaryBook = summarizeBook(settleRt)
            cvdSnap = cvdTotal
            cNow = curCandle
            cPrev = prevCandle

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

            for (p in pulls) {
                if (nowElapsed - p.elapsedMs <= 2_000L) {
                    if (p.isBid) pullB2 += p.usd else pullA2 += p.usd
                }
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

        val activePrices = vPrices.values.filter { it > 0.0 }
        val leadLagSpread = if (activePrices.size >= 2) {
            (activePrices.maxOrNull() ?: 0.0) - (activePrices.minOrNull() ?: 0.0)
        } else 0.0

        val settleRt = runtimes.getValue(effSettleVenue)
        val settleSil = vSil[effSettleVenue.key] ?: 99_999L
        val invalidReason = when {
            !settleRt.connected -> "SETTLE_DISCONNECTED"
            settlePx <= 0.0 -> "NO_SETTLE_PRICE"
            settleSil > cfg.maxSilenceMs -> "SETTLE_STALE_${settleSil}ms"
            connectedCount < 2 -> "TOO_FEW_VENUES_$connectedCount"
            settleRt.lastAdjustedLagMs > cfg.maxLagSpikeMs -> "SETTLE_LAG_${settleRt.lastAdjustedLagMs}ms"
            else -> ""
        }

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
            prevCandle = cPrev
        )
    }

    private fun deltaSince(q: ArrayDeque<PointRec>, currentVal: Double, nowElapsed: Long, windowMs: Long): Double {
        if (q.isEmpty() || currentVal == 0.0 && q.peekFirst()?.value == 0.0) return 0.0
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

    private fun trimPulls(nowElapsed: Long) {
        while (pulls.isNotEmpty() && nowElapsed - pulls.peekFirst()!!.elapsedMs > PULL_RETENTION_MS) {
            pulls.removeFirst()
        }
    }

    private fun trimHistory(q: ArrayDeque<PointRec>, nowElapsed: Long, maxAgeMs: Long) {
        while (q.isNotEmpty() && nowElapsed - q.peekFirst()!!.elapsedMs > maxAgeMs) {
            q.removeFirst()
        }
    }
}
