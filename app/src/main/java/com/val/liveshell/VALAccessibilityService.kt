package com.`val`.liveshell

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class VALAccessibilityService : AccessibilityService() {

    private data class NodeItem(
        val text: String,
        val desc: String,
        val id: String,
        val pkg: String,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val bounds: Rect
    ) {
        val label: String get() = text.ifBlank { desc }
    }

    companion object {
        @Volatile
        var instance: VALAccessibilityService? = null

        @Volatile
        var onPredikObservation: ((JSONObject) -> Unit)? = null

        @Volatile
        var lastPredikStateJson: String = "{}"

        @Volatile
        var lastPredikSeenElapsedMs: Long = 0L

        private val autoObserveEnabled = AtomicBoolean(true)
        private val extraAllowedPackages = HashSet<String>()

        private const val SCAN_THROTTLE_MS = 650L
        private const val MAX_SCAN_NODES = 180
        private const val MAX_SCAN_DEPTH = 16

        private val PRICE_REGEX = Regex(
            """\$?\s*([1-9]\d{1,2}(?:,\d{3})+(?:\.\d{1,4})?|[1-9]\d{4,5}(?:\.\d{1,4})?)"""
        )
        private val MULT_REGEX = Regex(
            """(?i)([1-9](?:\.\d{1,3})?)\s*[×xX](?![a-zA-Z0-9])"""
        )
        private val POOL_USD_REGEX = Regex(
            """(?i)\$\s*(\d{1,3}(?:,\d{3})*(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)\s*([kKmM]?)"""
        )
        private val TIMER_MMSS_REGEX = Regex("""\b(0?[01]):([0-5]\d)\b""")
        private val TIMER_SEC_REGEX = Regex("""(?i)\b(\d{1,2})\s*(?:s|sec|secs)\b""")
        private val ROUND_ID_REGEX = Regex("""(?i)(?:round\s*#?|id\s*:?\s*|#)\s*(\d{3,10})\b""")
        private val ARROW_REGEX = Regex("""[↑↓▲▼↗↘]""")

        fun setAutoObserve(enabled: Boolean) {
            autoObserveEnabled.set(enabled)
        }

        fun isAutoObserveEnabled(): Boolean = autoObserveEnabled.get()

        fun addObservedPackage(pkg: String) {
            val clean = pkg.trim().lowercase(Locale.US)
            if (clean.isNotEmpty()) {
                synchronized(extraAllowedPackages) { extraAllowedPackages.add(clean) }
            }
        }
    }

    @Volatile
    private var lastAutoScanElapsedMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!autoObserveEnabled.get()) return
        if (!VALCoreService.predikLabEnabled) return

        val evtPkg = event?.packageName?.toString()?.lowercase(Locale.US) ?: ""
        if (evtPkg.isEmpty() || evtPkg == packageName.lowercase(Locale.US)) return
        if (!isLikelyBrowserOrPredikPkg(evtPkg)) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastAutoScanElapsedMs < SCAN_THROTTLE_MS) return
        lastAutoScanElapsedMs = now

        runCatching {
            val parsed = scanPredikStateInternal(force = false, allowSelf = false)
            if (parsed.optBoolean("detected", false)) {
                dispatchPredikObservation(parsed)
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300L): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(50L, 2000L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun globalNav(action: String): Boolean {
        return when (action.lowercase(Locale.US)) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "screenshot" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
            } else {
                false
            }
            else -> false
        }
    }

    fun inputText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun tapNodeByText(query: String, exact: Boolean = false): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return false
        val roots = collectRoots(allowSelf = false)
        for (root in roots) {
            val found = findNodeByText(root, q, exact, 0) ?: continue
            var cursor: AccessibilityNodeInfo? = found
            var hops = 0
            while (cursor != null && hops < 4) {
                if (cursor.isClickable && cursor.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
                cursor = cursor.parent
                hops++
            }
            val rect = Rect()
            found.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                return tap(rect.exactCenterX(), rect.exactCenterY())
            }
        }
        return false
    }

    fun dumpUiTree(maxNodes: Int = 120): String {
        val cap = maxNodes.coerceIn(10, 300)
        val arr = JSONArray()
        val roots = collectRoots(allowSelf = true)
        for (root in roots) {
            if (arr.length() >= cap) break
            walkDump(root, 0, cap, arr)
        }
        return arr.toString()
    }

    fun scanPredikNow(allowSelf: Boolean = false): String {
        val parsed = runCatching { scanPredikStateInternal(force = true, allowSelf = allowSelf) }
            .getOrElse { JSONObject().put("detected", false).put("error", it.message ?: "scan_err") }
        if (parsed.optBoolean("detected", false)) {
            dispatchPredikObservation(parsed)
        }
        return parsed.toString()
    }

    fun getLastPredikStateJson(): String = lastPredikStateJson

    private fun isLikelyBrowserOrPredikPkg(pkgLower: String): Boolean {
        val extraMatch = synchronized(extraAllowedPackages) { extraAllowedPackages.contains(pkgLower) }
        if (extraMatch) return true
        if (pkgLower.contains("systemui") || pkgLower.contains("settings") || pkgLower.contains("keyguard")) {
            return false
        }
        return pkgLower.contains("predik") ||
            pkgLower.contains("chrome") ||
            pkgLower.contains("brave") ||
            pkgLower.contains("edge") ||
            pkgLower.contains("firefox") ||
            pkgLower.contains("kiwi") ||
            pkgLower.contains("opera") ||
            pkgLower.contains("duckduckgo") ||
            pkgLower.contains("chromium") ||
            pkgLower.contains("browser") ||
            pkgLower.contains("sbrowser") ||
            pkgLower.contains("webview") ||
            pkgLower.contains("heytap") ||
            pkgLower.contains("coloros")
    }

    private fun collectRoots(allowSelf: Boolean): List<AccessibilityNodeInfo> {
        val selfPkg = packageName.lowercase(Locale.US)
        val out = ArrayList<AccessibilityNodeInfo>(4)
        val seenWinIds = HashSet<Int>()

        val active = rootInActiveWindow
        if (active != null) {
            val p = active.packageName?.toString()?.lowercase(Locale.US) ?: ""
            if (allowSelf || p != selfPkg) {
                out.add(active)
                seenWinIds.add(active.windowId)
            }
        }

        runCatching {
            val winList = windows
            if (winList != null) {
                for (w in winList) {
                    val r = w.root ?: continue
                    if (seenWinIds.contains(r.windowId)) continue
                    val p = r.packageName?.toString()?.lowercase(Locale.US) ?: ""
                    if (!allowSelf && p == selfPkg) continue
                    if (!isLikelyBrowserOrPredikPkg(p) && !allowSelf) continue
                    out.add(r)
                    seenWinIds.add(r.windowId)
                }
            }
        }
        return out
    }

    private fun walkDump(node: AccessibilityNodeInfo?, depth: Int, cap: Int, arr: JSONArray) {
        if (node == null || arr.length() >= cap || depth > MAX_SCAN_DEPTH) return
        val txt = node.text?.toString() ?: ""
        val desc = node.contentDescription?.toString() ?: ""
        val id = node.viewIdResourceName ?: ""
        val pkg = node.packageName?.toString() ?: ""
        if (txt.isNotEmpty() || desc.isNotEmpty() || node.isClickable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            arr.put(JSONObject().apply {
                put("text", txt)
                put("desc", desc)
                put("id", id)
                put("pkg", pkg)
                put("clickable", node.isClickable)
                put("editable", node.isEditable)
                put("scrollable", node.isScrollable)
                put("cx", rect.centerX())
                put("cy", rect.centerY())
            })
        }
        for (i in 0 until node.childCount) {
            if (arr.length() >= cap) break
            walkDump(node.getChild(i), depth + 1, cap, arr)
        }
    }

    private fun findNodeByText(
        node: AccessibilityNodeInfo?,
        query: String,
        exact: Boolean,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (node == null || depth > MAX_SCAN_DEPTH) return null
        val txt = node.text?.toString()?.trim() ?: ""
        val desc = node.contentDescription?.toString()?.trim() ?: ""
        val match = if (exact) {
            txt.equals(query, ignoreCase = true) || desc.equals(query, ignoreCase = true)
        } else {
            txt.contains(query, ignoreCase = true) || desc.contains(query, ignoreCase = true)
        }
        if (match) return node
        for (i in 0 until node.childCount) {
            val childMatch = findNodeByText(node.getChild(i), query, exact, depth + 1)
            if (childMatch != null) return childMatch
        }
        return null
    }

    private fun scanPredikStateInternal(force: Boolean, allowSelf: Boolean): JSONObject {
        val roots = collectRoots(allowSelf = allowSelf)
        var bestResult = JSONObject().put("detected", false)

        for (root in roots) {
            val items = ArrayList<NodeItem>(96)
            collectNodeItems(root, 0, items)
            if (items.isEmpty()) continue
            val candidate = parsePredikFromNodes(items, force)
            if (candidate.optBoolean("detected", false)) {
                bestResult = candidate
                break
            }
        }
        return bestResult
    }

    private fun collectNodeItems(
        node: AccessibilityNodeInfo?,
        depth: Int,
        out: MutableList<NodeItem>
    ) {
        if (node == null || out.size >= MAX_SCAN_NODES || depth > MAX_SCAN_DEPTH) return
        val txt = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (txt.isNotEmpty() || desc.isNotEmpty()) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            out.add(
                NodeItem(
                    text = txt,
                    desc = desc,
                    id = node.viewIdResourceName.orEmpty(),
                    pkg = node.packageName?.toString().orEmpty(),
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    scrollable = node.isScrollable,
                    bounds = rect
                )
            )
        }
        for (i in 0 until node.childCount) {
            if (out.size >= MAX_SCAN_NODES) break
            collectNodeItems(node.getChild(i), depth + 1, out)
        }
    }

    private fun parsePredikFromNodes(items: List<NodeItem>, force: Boolean): JSONObject {
        val joined = items.joinToString(" | ") { it.label }.lowercase(Locale.US)
        val hasPredikBrand = joined.contains("predik")
        val hasBtc = joined.contains("btc") || joined.contains("bitcoin")
        val hasUpDown = joined.contains("up") && joined.contains("down")
        val hasTargetOrLive = joined.contains("target") || joined.contains("price to beat") || joined.contains("live")
        val hasMult = MULT_REGEX.containsMatchIn(joined)

        val detected = hasPredikBrand || (hasBtc && hasUpDown && (hasTargetOrLive || hasMult))
        if (!detected && !force) {
            return JSONObject().put("detected", false)
        }

        var livePrice = 0.0
        var targetPrice = 0.0
        var fallbackPrice = 0.0
        var multUp = 0.0
        var multDown = 0.0
        var poolUp = 0.0
        var poolDown = 0.0
        var remainingMs = -1L
        var roundId = ""
        var phase = "UNKNOWN"
        val recentList = ArrayList<String>(12)

        var sawLock = false
        var sawBid = false
        var recentIdx = -1

        for (i in items.indices) {
            val raw = items[i].label
            val low = raw.lowercase(Locale.US)
            val prevLow = if (i > 0) items[i - 1].label.lowercase(Locale.US) else ""
            val nextLabel = if (i + 1 < items.size) items[i + 1].label else ""
            val next2Label = if (i + 2 < items.size) items[i + 2].label else ""

            if (low.contains("locked") || low.contains("betting closed") || low.contains("entries closed") ||
                low.contains("resolving") || low.contains("settling") || low.contains("awaiting")
            ) {
                sawLock = true
            } else if (low.contains("place bet") || low.contains("entries open") || low.contains("bid open") ||
                low == "open" || low == "bid" || low.contains("predict")
            ) {
                sawBid = true
            }

            if (roundId.isEmpty()) {
                ROUND_ID_REGEX.find(raw)?.groupValues?.getOrNull(1)?.let { roundId = it }
            }

            // BTC Prices (Target vs Live)
            val pxHere = extractBtcPrice(raw)
            if (pxHere > 0.0) {
                when {
                    low.contains("target") || low.contains("beat") || low.contains("strike") ||
                        prevLow.contains("target") || prevLow.contains("beat") || prevLow.contains("strike") -> {
                        if (targetPrice <= 0.0) targetPrice = pxHere
                    }
                    low.contains("live") || low.contains("current") || low.contains("spot") ||
                        prevLow.contains("live") || prevLow.contains("current") -> {
                        livePrice = pxHere
                    }
                    else -> {
                        if (fallbackPrice <= 0.0) fallbackPrice = pxHere
                    }
                }
            } else {
                if (targetPrice <= 0.0 && (low.contains("target") || low.contains("price to beat") || low.contains("strike"))) {
                    val np = extractBtcPrice(nextLabel).takeIf { it > 0.0 } ?: extractBtcPrice(next2Label)
                    if (np > 0.0) targetPrice = np
                }
                if (livePrice <= 0.0 && (low == "live" || low.contains("live price") || low.contains("current price"))) {
                    val np = extractBtcPrice(nextLabel).takeIf { it > 0.0 } ?: extractBtcPrice(next2Label)
                    if (np > 0.0) livePrice = np
                }
            }

            // UP / DOWN Multipliers (same node or adjacent node)
            if (multUp <= 0.0 && isUpToken(low)) {
                val m = extractMult(raw).takeIf { it > 1.0 }
                    ?: extractMult(nextLabel).takeIf { it > 1.0 }
                    ?: extractMult(next2Label)
                if (m > 1.0) multUp = m
            }
            if (multDown <= 0.0 && isDownToken(low)) {
                val m = extractMult(raw).takeIf { it > 1.0 }
                    ?: extractMult(nextLabel).takeIf { it > 1.0 }
                    ?: extractMult(next2Label)
                if (m > 1.0) multDown = m
            }

            // UP / DOWN Pool USD (only when clearly labeled with pool/vol)
            if (low.contains("pool") || prevLow.contains("pool")) {
                if (poolUp <= 0.0 && isUpToken(low)) {
                    poolUp = extractUsdAmount(raw).takeIf { it > 0.0 } ?: extractUsdAmount(nextLabel)
                }
                if (poolDown <= 0.0 && isDownToken(low)) {
                    poolDown = extractUsdAmount(raw).takeIf { it > 0.0 } ?: extractUsdAmount(nextLabel)
                }
            }

            // Countdown timer (skip top status bar clock area unless explicitly 00:xx)
            if (remainingMs < 0L) {
                val mmss = TIMER_MMSS_REGEX.find(raw)
                if (mmss != null && (items[i].bounds.centerY() > 80 || raw.startsWith("00:"))) {
                    val mins = mmss.groupValues[1].toLongOrNull() ?: 0L
                    val secs = mmss.groupValues[2].toLongOrNull() ?: 0L
                    if (mins <= 1L && secs in 0L..59L) {
                        remainingMs = (mins * 60L + secs) * 1000L
                    }
                } else {
                    val secM = TIMER_SEC_REGEX.find(raw)
                    if (secM != null && items[i].bounds.centerY() > 80) {
                        val secs = secM.groupValues[1].toLongOrNull() ?: -1L
                        if (secs in 0L..59L) remainingMs = secs * 1000L
                    }
                }
            }

            if (recentIdx < 0 && (low.contains("recent") || low.contains("history") || low.contains("last rounds"))) {
                recentIdx = i
            }
        }

        // Collect recent outcome arrows after "Recent" label
        if (recentIdx >= 0) {
            val end = (recentIdx + 16).coerceAtMost(items.size)
            for (j in recentIdx until end) {
                if (recentList.size >= 12) break
                val t = items[j].label
                for (m in ARROW_REGEX.findAll(t)) {
                    if (recentList.size >= 12) break
                    val ch = m.value
                    recentList.add(if (ch == "↑" || ch == "▲" || ch == "↗") "U" else "D")
                }
                if (recentList.size < 12) {
                    val low = t.lowercase(Locale.US)
                    if (low == "u" || low == "up") recentList.add("U")
                    else if (low == "d" || low == "dn" || low == "down") recentList.add("D")
                }
            }
        }

        val finalLive = if (livePrice > 0.0) livePrice else fallbackPrice
        phase = when {
            sawLock -> "LOCK"
            sawBid -> "BID"
            remainingMs in 0L..10_000L && hasMult -> "LOCK"
            remainingMs > 10_000L -> "BID"
            else -> "UNKNOWN"
        }

        val pkg = items.firstOrNull()?.pkg.orEmpty()
        return JSONObject().apply {
            put("detected", detected)
            put("ts", System.currentTimeMillis())
            put("pkg", pkg)
            put("price", finalLive)
            put("targetPrice", targetPrice)
            put("phase", phase)
            put("remainingMs", remainingMs)
            put("multUp", multUp)
            put("multDown", multDown)
            put("poolUp", poolUp)
            put("poolDown", poolDown)
            put("roundId", roundId)
            put("recentOutcomes", recentList.joinToString(""))
        }
    }

    private fun dispatchPredikObservation(parsed: JSONObject) {
        lastPredikStateJson = parsed.toString()
        lastPredikSeenElapsedMs = SystemClock.elapsedRealtime()

        val px = parsed.optDouble("price", 0.0)
        val phase = parsed.optString("phase", "UNKNOWN")
        val remMs = parsed.optLong("remainingMs", -1L)
        val pUp = parsed.optDouble("poolUp", 0.0)
        val pDn = parsed.optDouble("poolDown", 0.0)
        val rId = parsed.optString("roundId", "")

        runCatching {
            onPredikObservation?.invoke(parsed)
        }
        // Safe 6-arg call compatible with current VALCoreService.kt
        if (VALCoreService.instance != null && px > 0.0) {
            runCatching {
                VALCoreService.updatePredikObservation(px, phase, remMs, pUp, pDn, rId)
            }
        }
    }

    private fun isUpToken(low: String): Boolean =
        low == "up" || low.startsWith("up ") || low.startsWith("up\n") || low.startsWith("↑") ||
            low.contains("higher") || Regex("""\bup\b""").containsMatchIn(low) && !low.contains("down")

    private fun isDownToken(low: String): Boolean =
        low == "down" || low.startsWith("down ") || low.startsWith("down\n") || low.startsWith("↓") ||
            low.contains("lower") || Regex("""\bdown\b""").containsMatchIn(low) && !low.contains("up")

    private fun extractBtcPrice(raw: String): Double {
        val m = PRICE_REGEX.find(raw) ?: return 0.0
        val clean = m.groupValues[1].replace(",", "")
        val v = clean.toDoubleOrNull() ?: return 0.0
        return if (v in 5_000.0..1_000_000.0) v else 0.0
    }

    private fun extractMult(raw: String): Double {
        val m = MULT_REGEX.find(raw) ?: return 0.0
        val v = m.groupValues[1].toDoubleOrNull() ?: return 0.0
        return if (v in 1.01..20.0) v else 0.0
    }

    private fun extractUsdAmount(raw: String): Double {
        val m = POOL_USD_REGEX.find(raw) ?: return 0.0
        val base = m.groupValues[1].replace(",", "").toDoubleOrNull() ?: return 0.0
        val suffix = m.groupValues[2].lowercase(Locale.US)
        val mult = when (suffix) {
            "k" -> 1_000.0
            "m" -> 1_000_000.0
            else -> 1.0
        }
        val v = base * mult
        return if (v in 1.0..5_000_000.0) v else 0.0
    }
}
