package com.`val`.liveshell

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * VAL OS v5.0 — Predik Reader, Ghost-Hands & Live Frame Capture Service
 *
 * Preserves full Build #34 API compatibility while adding:
 * - Predik 10s / 30s / 60s tab detection & WRONG_TAB guard (node state + timer range).
 * - INR (₹ / Rs / INR) and USD ($) pool extraction with multiplier-based UP/DOWN split.
 * - Both legacy `phase` (BID/LOCK/RESULTS) and `v5Phase` (PREDICT/DUELING/RESULTS),
 *   plus `lockEpochMs`, `synced`, and continuous synthetic `roundId` fallback.
 * - Adaptive t - 2s scan loop (400ms normal, 180ms hot window).
 * - Android 11+ (API 30+) takeScreenshot() live frame callback (`onScreenFrame`) with
 *   rate-limit backoff and strict HardwareBuffer/Bitmap cleanup for VisualSpikeArchive.
 */
class VALAccessibilityService : AccessibilityService() {

    private data class NodeItem(
        val text: String,
        val desc: String,
        val id: String,
        val pkg: String,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val selected: Boolean,
        val checked: Boolean,
        val parentSelected: Boolean,
        val bounds: Rect
    ) {
        val label: String get() = text.ifBlank { desc }
    }

    companion object {
        @Volatile
        var instance: VALAccessibilityService? = null

        @Volatile
        var onPredikObservation: ((JSONObject) -> Unit)? = null

        // v5.0 hooks for VisualSpikeArchive & HUD warnings (set by VALCoreService)
        @Volatile
        var onScreenFrame: ((Bitmap, Long) -> Unit)? = null

        @Volatile
        var onPredikTabWarning: ((Int) -> Unit)? = null

        @Volatile
        var lastPredikStateJson: String = "{}"

        @Volatile
        var lastV5PredikMetaJson: String = "{}"

        @Volatile
        var lastPredikSeenElapsedMs: Long = 0L

        @Volatile
        var lastAggrWindowDetected: Boolean = false

        private val autoObserveEnabled = AtomicBoolean(true)
        private val screenCaptureEnabled = AtomicBoolean(true)
        private val hotMode = AtomicBoolean(false)
        private val extraAllowedPackages = HashSet<String>()

        private const val LOOP_TICK_MS = 180L
        private const val SCAN_NORMAL_MS = 400L
        private const val SCAN_HOT_MS = 180L
        private const val EVENT_THROTTLE_MS = 350L
        private const val CAPTURE_BASE_INTERVAL_MS = 550L
        private const val CAPTURE_HOT_INTERVAL_MS = 360L
        private const val CAPTURE_MAX_BACKOFF_MS = 1_200L
        private const val TAB_WARN_COOLDOWN_MS = 3_500L

        private const val MAX_SCAN_NODES = 240
        private const val MAX_SCAN_DEPTH = 18

        // Safe numeric codes matching Android AccessibilityService TakeScreenshotCallback
        private const val TS_ERR_NO_ACCESS = 2     // ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS
        private const val TS_ERR_TOO_FAST = 3      // ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
        private const val TS_ERR_SECURE_WIN = 6    // ERROR_TAKE_SCREENSHOT_SECURE_WINDOW (API 34)

        private val PRICE_REGEX = Regex(
            """\$?\s*([1-9]\d{1,2}(?:,\d{3})+(?:\.\d{1,4})?|[1-9]\d{4,5}(?:\.\d{1,4})?)"""
        )
        private val MULT_REGEX = Regex(
            """(?i)([1-9](?:\.\d{1,3})?)\s*[×xX](?![a-zA-Z0-9])"""
        )
        private val POOL_USD_REGEX = Regex(
            """(?i)\$\s*(\d{1,3}(?:,\d{3})*(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)\s*([kKmM]?)"""
        )
        private val POOL_INR_REGEX = Regex(
            """(?i)(?:₹|rs\.?|inr)\s*(\d{1,3}(?:,\d{2,3})*(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)\s*([kKmM]?)"""
        )
        private val INR_PREFIX_REGEX = Regex("""(?i)(?:₹|\brs\.?\b|\binr\b)""")
        private val TIMER_MMSS_REGEX = Regex("""\b(0?[01]):([0-5]\d)\b""")
        private val TIMER_SEC_DEC_REGEX = Regex("""(?i)\b(\d{1,2}(?:\.\d)?)\s*(?:s|sec|secs)\b""")
        private val ROUND_ID_REGEX = Regex("""(?i)(?:round\s*#?|id\s*:?\s*|#)\s*(\d{3,10})\b""")
        private val TAB_10S_REGEX = Regex("""(?i)^\s*10\s*(?:s|sec|secs)\b""")
        private val TAB_30S_REGEX = Regex("""(?i)^\s*30\s*(?:s|sec|secs)\b""")
        private val TAB_60S_REGEX = Regex("""(?i)^\s*(?:60\s*(?:s|sec|secs)|1\s*(?:m|min))\b""")
        private val ARROW_REGEX = Regex("""[↑↓▲▼↗↘]""")

        fun setAutoObserve(enabled: Boolean) {
            autoObserveEnabled.set(enabled)
        }

        fun isAutoObserveEnabled(): Boolean = autoObserveEnabled.get()

        fun setScreenCaptureEnabled(enabled: Boolean) {
            screenCaptureEnabled.set(enabled)
        }

        fun isScreenCaptureEnabled(): Boolean = screenCaptureEnabled.get()

        fun setCaptureHotMode(hot: Boolean) {
            hotMode.set(hot)
        }

        fun addObservedPackage(pkg: String) {
            val clean = pkg.trim().lowercase(Locale.US)
            if (clean.isNotEmpty()) {
                synchronized(extraAllowedPackages) { extraAllowedPackages.add(clean) }
            }
        }
    }

    private var loopExecutor: ScheduledExecutorService? = null
    private var loopFuture: ScheduledFuture<*>? = null
    private var captureExecutor: ScheduledExecutorService? = null

    private val captureInFlight = AtomicBoolean(false)
    private val capturedFramesCount = AtomicLong(0L)
    private val captureErrorsCount = AtomicLong(0L)

    @Volatile private var lastAutoScanElapsedMs: Long = 0L
    @Volatile private var lastLoopScanElapsedMs: Long = 0L
    @Volatile private var lastCaptureReqElapsedMs: Long = 0L
    @Volatile private var lastCaptureOkElapsedMs: Long = 0L
    @Volatile private var captureCooldownUntilElapsedMs: Long = 0L
    @Volatile private var adaptiveCaptureGapMs: Long = CAPTURE_BASE_INTERVAL_MS
    @Volatile private var lastCaptureError: String = ""
    @Volatile private var lastTabWarnElapsedMs: Long = 0L

    // Synthetic round ID continuity when Predik UI hides numeric #id
    private val roundLock = Any()
    private var activeRoundId: String = ""
    private var activeRoundPhase: String = "UNKNOWN"
    private var activeRoundLastRemMs: Long = -1L
    private var activeRoundStartedWallMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        startCaptureLoop()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!autoObserveEnabled.get()) return
        if (!VALCoreService.predikLabEnabled) return

        val evtPkg = event?.packageName?.toString()?.lowercase(Locale.US) ?: ""
        if (evtPkg.isEmpty() || evtPkg == packageName.lowercase(Locale.US)) return
        if (!isLikelyBrowserOrPredikPkg(evtPkg)) return

        val now = SystemClock.elapsedRealtime()
        val throttle = if (hotMode.get()) SCAN_HOT_MS else EVENT_THROTTLE_MS
        if (now - lastAutoScanElapsedMs < throttle) return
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
        stopCaptureLoop()
        onScreenFrame = null
        instance = null
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // Adaptive Loop (DOM scan + API 30+ live screen frame capture)
    // -------------------------------------------------------------------------

    fun startCaptureLoop() {
        if (loopFuture != null && loopFuture?.isCancelled == false) return
        val lExec = loopExecutor ?: Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "VAL-A11yLoop").apply { isDaemon = true }
        }.also { loopExecutor = it }

        if (captureExecutor == null) {
            captureExecutor = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "VAL-A11yCapture").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
                }
            }
        }

        loopFuture = lExec.scheduleAtFixedRate({
            runCatching { onLoopTick() }
        }, LOOP_TICK_MS, LOOP_TICK_MS, TimeUnit.MILLISECONDS)
    }

    fun stopCaptureLoop() {
        runCatching { loopFuture?.cancel(false) }
        loopFuture = null
        runCatching { loopExecutor?.shutdownNow() }
        loopExecutor = null
        runCatching { captureExecutor?.shutdownNow() }
        captureExecutor = null
        captureInFlight.set(false)
    }

    private fun onLoopTick() {
        if (!autoObserveEnabled.get() || !VALCoreService.predikLabEnabled) {
            hotMode.set(false)
            return
        }

        val nowEl = SystemClock.elapsedRealtime()
        val scanGap = if (hotMode.get()) SCAN_HOT_MS else SCAN_NORMAL_MS
        if (nowEl - lastLoopScanElapsedMs >= scanGap) {
            lastLoopScanElapsedMs = nowEl
            val parsed = runCatching { scanPredikStateInternal(force = false, allowSelf = false) }.getOrNull()
            if (parsed != null && parsed.optBoolean("detected", false)) {
                dispatchPredikObservation(parsed)
            }
        }

        // Only capture frames when enabled AND a live listener (VisualSpikeArchive) is attached
        if (screenCaptureEnabled.get() && onScreenFrame != null) {
            val minGap = maxOf(
                adaptiveCaptureGapMs,
                if (hotMode.get()) CAPTURE_HOT_INTERVAL_MS else CAPTURE_BASE_INTERVAL_MS
            )
            if (nowEl >= captureCooldownUntilElapsedMs && (nowEl - lastCaptureReqElapsedMs) >= minGap) {
                captureFrameNow("AUTO")
            }
        }
    }

    fun captureFrameNow(reason: String = "MANUAL"): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            lastCaptureError = "API_BELOW_30"
            return false
        }
        val frameCb = onScreenFrame ?: run {
            lastCaptureError = "NO_FRAME_LISTENER"
            return false
        }
        val capExec = captureExecutor ?: Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "VAL-A11yCapture").apply { isDaemon = true }
        }.also { captureExecutor = it }

        if (!captureInFlight.compareAndSet(false, true)) return false
        lastCaptureReqElapsedMs = SystemClock.elapsedRealtime()

        return try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                capExec,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val nowWall = System.currentTimeMillis()
                        var hwBmp: Bitmap? = null
                        var softBmp: Bitmap? = null
                        try {
                            val hwBuf = screenshot.hardwareBuffer
                            try {
                                hwBmp = Bitmap.wrapHardwareBuffer(hwBuf, screenshot.colorSpace)
                                softBmp = hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                            } finally {
                                runCatching { hwBuf.close() }
                            }
                            if (softBmp != null && !softBmp.isRecycled) {
                                capturedFramesCount.incrementAndGet()
                                lastCaptureError = ""
                                lastCaptureOkElapsedMs = SystemClock.elapsedRealtime()
                                val floor = if (hotMode.get()) CAPTURE_HOT_INTERVAL_MS else CAPTURE_BASE_INTERVAL_MS
                                adaptiveCaptureGapMs = (adaptiveCaptureGapMs - 20L).coerceAtLeast(floor)
                                frameCb.invoke(softBmp, nowWall)
                            } else {
                                captureErrorsCount.incrementAndGet()
                                lastCaptureError = "BITMAP_COPY_NULL"
                            }
                        } catch (t: Throwable) {
                            captureErrorsCount.incrementAndGet()
                            lastCaptureError = (t.message ?: "CAPTURE_PROC_ERR").take(80)
                        } finally {
                            runCatching { hwBmp?.recycle() }
                            runCatching { softBmp?.recycle() }
                            captureInFlight.set(false)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        captureErrorsCount.incrementAndGet()
                        val nowEl = SystemClock.elapsedRealtime()
                        when (errorCode) {
                            TS_ERR_TOO_FAST -> {
                                adaptiveCaptureGapMs = (adaptiveCaptureGapMs + 120L).coerceAtMost(CAPTURE_MAX_BACKOFF_MS)
                                lastCaptureError = "INTERVAL_SHORT_$errorCode"
                            }
                            TS_ERR_NO_ACCESS -> {
                                captureCooldownUntilElapsedMs = nowEl + 5_000L
                                lastCaptureError = "MISSING_CAN_TAKE_SCREENSHOT_FLAG"
                            }
                            TS_ERR_SECURE_WIN -> {
                                captureCooldownUntilElapsedMs = nowEl + 2_000L
                                lastCaptureError = "SECURE_WINDOW_$errorCode"
                            }
                            else -> {
                                captureCooldownUntilElapsedMs = nowEl + 1_200L
                                lastCaptureError = "CAPTURE_ERR_$errorCode"
                            }
                        }
                        captureInFlight.set(false)
                    }
                }
            )
            true
        } catch (t: Throwable) {
            captureInFlight.set(false)
            captureErrorsCount.incrementAndGet()
            lastCaptureError = (t.message ?: "TAKE_SCREENSHOT_THROW").take(80)
            false
        }
    }

    fun getCaptureStatsJson(): String = JSONObject().apply {
        put("apiSupported", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        put("screenCaptureEnabled", screenCaptureEnabled.get())
        put("autoObserveEnabled", autoObserveEnabled.get())
        put("hotMode", hotMode.get())
        put("hasFrameListener", onScreenFrame != null)
        put("capturedFrames", capturedFramesCount.get())
        put("captureErrors", captureErrorsCount.get())
        put("adaptiveGapMs", adaptiveCaptureGapMs)
        put("lastCaptureOkAgoMs", if (lastCaptureOkElapsedMs > 0L) SystemClock.elapsedRealtime() - lastCaptureOkElapsedMs else -1L)
        put("lastCaptureError", lastCaptureError)
        put("aggrWindowDetected", lastAggrWindowDetected)
    }.toString()

    // -------------------------------------------------------------------------
    // Ghost-Hands Controls (Build #34 preserved 100%)
    // -------------------------------------------------------------------------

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

    fun getLastV5PredikMetaJson(): String = lastV5PredikMetaJson

    // -------------------------------------------------------------------------
    // Window Filtering & Node Collection
    // -------------------------------------------------------------------------

    private fun isLikelyBrowserOrPredikPkg(pkgLower: String): Boolean {
        val extraMatch = synchronized(extraAllowedPackages) { extraAllowedPackages.contains(pkgLower) }
        if (extraMatch) return true
        if (pkgLower.contains("systemui") || pkgLower.contains("settings") || pkgLower.contains("keyguard")) {
            return false
        }
        return pkgLower.contains("predik") ||
            pkgLower.contains("aggr") ||
            pkgLower.contains("chrome") ||
            pkgLower.contains("brave") ||
            pkgLower.contains("edge") ||
            pkgLower.contains("firefox") ||
            pkgLower.contains("fenix") ||
            pkgLower.contains("kiwi") ||
            pkgLower.contains("opera") ||
            pkgLower.contains("duckduckgo") ||
            pkgLower.contains("chromium") ||
            pkgLower.contains("browser") ||
            pkgLower.contains("sbrowser") ||
            pkgLower.contains("vivaldi") ||
            pkgLower.contains("yandex") ||
            pkgLower.contains("webview") ||
            pkgLower.contains("heytap") ||
            pkgLower.contains("coloros") ||
            pkgLower.contains("vivo") ||
            pkgLower.contains("iqoo")
    }

    private fun collectRoots(allowSelf: Boolean): List<AccessibilityNodeInfo> {
        val selfPkg = packageName.lowercase(Locale.US)
        val out = ArrayList<AccessibilityNodeInfo>(6)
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
                put("selected", node.isSelected)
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

    // -------------------------------------------------------------------------
    // Predik DOM Parser (v5.0 INR/USD Pool + 10s/30s/60s Tab + v5Phase)
    // -------------------------------------------------------------------------

    private fun scanPredikStateInternal(force: Boolean, allowSelf: Boolean): JSONObject {
        val roots = collectRoots(allowSelf = allowSelf)
        var bestResult = JSONObject().put("detected", false)
        var sawAggr = false

        for (root in roots) {
            val items = ArrayList<NodeItem>(120)
            collectNodeItems(root, 0, items)
            if (items.isEmpty()) continue

            val lowJoin = items.joinToString(" | ") { it.label }.lowercase(Locale.US)
            if (lowJoin.contains("aggr.trade") || (lowJoin.contains("cvd") && lowJoin.contains("liq"))) {
                sawAggr = true
            }

            val candidate = parsePredikFromNodes(items, force)
            if (candidate.optBoolean("detected", false)) {
                bestResult = candidate
            }
        }
        lastAggrWindowDetected = sawAggr
        bestResult.put("aggrWindowDetected", sawAggr)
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
            val parentSel = runCatching { node.parent?.isSelected == true }.getOrDefault(false)
            out.add(
                NodeItem(
                    text = txt,
                    desc = desc,
                    id = node.viewIdResourceName.orEmpty(),
                    pkg = node.packageName?.toString().orEmpty(),
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    scrollable = node.isScrollable,
                    selected = node.isSelected,
                    checked = node.isChecked,
                    parentSelected = parentSel,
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
        val nowWall = System.currentTimeMillis()
        val joined = items.joinToString(" | ") { it.label }.lowercase(Locale.US)
        val hasPredikBrand = joined.contains("predik")
        val hasBtc = joined.contains("btc") || joined.contains("bitcoin")
        val hasUpDown = joined.contains("up") && joined.contains("down")
        val hasTargetOrLive = joined.contains("target") || joined.contains("price to beat") ||
            joined.contains("settle") || joined.contains("live")
        val hasMult = MULT_REGEX.containsMatchIn(joined)
        val hasPoolOrTabs = joined.contains("pool") || joined.contains("dueling") || joined.contains("predict")

        val detected = hasPredikBrand || (hasBtc && hasUpDown && (hasTargetOrLive || hasMult || hasPoolOrTabs))
        if (!detected && !force) {
            return JSONObject().put("detected", false)
        }

        var livePrice = 0.0
        var targetPrice = 0.0
        var fallbackPrice = 0.0
        var multUp = 0.0
        var multDown = 0.0
        var poolInr = 0.0
        var poolUp = 0.0
        var poolDown = 0.0
        var remainingMs = -1L
        var explicitRoundId = ""
        var selectedTabSeconds = 0
        var tabSource = "DEFAULT_10S"
        val recentList = ArrayList<String>(14)

        var sawResults = false
        var sawDueling = false
        var sawPredict = false
        var recentIdx = -1

        for (i in items.indices) {
            val item = items[i]
            val raw = item.label
            val low = raw.lowercase(Locale.US)
            val prevLow = if (i > 0) items[i - 1].label.lowercase(Locale.US) else ""
            val nextLabel = if (i + 1 < items.size) items[i + 1].label else ""
            val next2Label = if (i + 2 < items.size) items[i + 2].label else ""

            // 1. Tab detection (10s / 30s / 60s)
            val isMarkedSelected = item.selected || item.checked || item.parentSelected ||
                low.contains("selected") || low.contains("active")
            if (selectedTabSeconds == 0 && isMarkedSelected) {
                when {
                    TAB_10S_REGEX.containsMatchIn(raw) -> {
                        selectedTabSeconds = 10
                        tabSource = "SELECTED_NODE"
                    }
                    TAB_30S_REGEX.containsMatchIn(raw) -> {
                        selectedTabSeconds = 30
                        tabSource = "SELECTED_NODE"
                    }
                    TAB_60S_REGEX.containsMatchIn(raw) -> {
                        selectedTabSeconds = 60
                        tabSource = "SELECTED_NODE"
                    }
                }
            }

            // 2. Phase keywords (PREDICT / DUELING / RESULTS)
            when {
                low.contains("results") || low.contains("result") || low.contains("you won") ||
                    low.contains("you lost") || low.contains("up won") || low.contains("down won") ||
                    low.contains("round ended") || low.contains("winner") -> sawResults = true
                low.contains("dueling") || low.contains("locked") || low.contains("betting closed") ||
                    low.contains("entries closed") || low.contains("resolving") ||
                    low.contains("settling") || low.contains("awaiting") -> sawDueling = true
                low.contains("predict") || low.contains("place bet") || low.contains("entries open") ||
                    low.contains("bid open") || low == "open" || low == "bid" -> sawPredict = true
            }

            // 3. Explicit Round ID
            if (explicitRoundId.isEmpty()) {
                ROUND_ID_REGEX.find(raw)?.groupValues?.getOrNull(1)?.let { explicitRoundId = it }
            }

            // 4. BTC Prices (Settle/Target vs Live; ignores ₹/INR numbers)
            val pxHere = extractBtcPrice(raw)
            if (pxHere > 0.0) {
                when {
                    low.contains("target") || low.contains("beat") || low.contains("strike") ||
                        low.contains("settle") || prevLow.contains("target") ||
                        prevLow.contains("beat") || prevLow.contains("strike") ||
                        prevLow.contains("settle") -> {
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
                if (targetPrice <= 0.0 && (low.contains("target") || low.contains("price to beat") ||
                        low.contains("strike") || low.contains("settle"))
                ) {
                    val np = extractBtcPrice(nextLabel).takeIf { it > 0.0 } ?: extractBtcPrice(next2Label)
                    if (np > 0.0) targetPrice = np
                }
                if (livePrice <= 0.0 && (low == "live" || low.contains("live price") || low.contains("current price"))) {
                    val np = extractBtcPrice(nextLabel).takeIf { it > 0.0 } ?: extractBtcPrice(next2Label)
                    if (np > 0.0) livePrice = np
                }
            }

            // 5. UP / DOWN Multipliers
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

            // 6. Pool extraction (INR ₹ primary + USD $ fallback)
            if (poolInr <= 0.0) {
                val inrDirect = extractInrAmount(raw)
                if (inrDirect > 0.0 && (low.contains("pool") || prevLow.contains("pool") || INR_PREFIX_REGEX.containsMatchIn(raw))) {
                    poolInr = inrDirect
                } else if (low.contains("pool")) {
                    val np = extractInrAmount(nextLabel).takeIf { it > 0.0 } ?: extractInrAmount(next2Label)
                    if (np > 0.0) poolInr = np
                }
            }
            if (low.contains("pool") || prevLow.contains("pool")) {
                if (poolUp <= 0.0 && isUpToken(low)) {
                    poolUp = extractInrAmount(raw).takeIf { it > 0.0 }
                        ?: extractUsdAmount(raw).takeIf { it > 0.0 }
                        ?: extractInrAmount(nextLabel).takeIf { it > 0.0 }
                        ?: extractUsdAmount(nextLabel)
                }
                if (poolDown <= 0.0 && isDownToken(low)) {
                    poolDown = extractInrAmount(raw).takeIf { it > 0.0 }
                        ?: extractUsdAmount(raw).takeIf { it > 0.0 }
                        ?: extractInrAmount(nextLabel).takeIf { it > 0.0 }
                        ?: extractUsdAmount(nextLabel)
                }
            }

            // 7. Countdown timer (skips top status bar clock area unless 00:xx)
            if (remainingMs < 0L) {
                val mmss = TIMER_MMSS_REGEX.find(raw)
                if (mmss != null && (item.bounds.centerY() > 80 || raw.startsWith("00:"))) {
                    val mins = mmss.groupValues[1].toLongOrNull() ?: 0L
                    val secs = mmss.groupValues[2].toLongOrNull() ?: 0L
                    if (mins <= 1L && secs in 0L..59L) {
                        remainingMs = (mins * 60L + secs) * 1000L
                    }
                } else if (!TAB_10S_REGEX.matches(raw) && !TAB_30S_REGEX.matches(raw) && !TAB_60S_REGEX.matches(raw)) {
                    val secM = TIMER_SEC_DEC_REGEX.find(raw)
                    if (secM != null && item.bounds.centerY() > 80) {
                        val secsD = secM.groupValues[1].toDoubleOrNull() ?: -1.0
                        if (secsD in 0.0..65.0) remainingMs = Math.round(secsD * 1000.0)
                    }
                }
            }

            if (recentIdx < 0 && (low.contains("recent") || low.contains("history") || low.contains("last rounds"))) {
                recentIdx = i
            }
        }

        // Collect recent outcome dots/arrows after "Recent" label
        if (recentIdx >= 0) {
            val end = (recentIdx + 18).coerceAtMost(items.size)
            for (j in recentIdx until end) {
                if (recentList.size >= 14) break
                val t = items[j].label
                for (m in ARROW_REGEX.findAll(t)) {
                    if (recentList.size >= 14) break
                    val ch = m.value
                    recentList.add(if (ch == "↑" || ch == "▲" || ch == "↗") "U" else "D")
                }
                if (recentList.size < 14) {
                    val low = t.lowercase(Locale.US)
                    if (low == "u" || low == "up") recentList.add("U")
                    else if (low == "d" || low == "dn" || low == "down") recentList.add("D")
                }
            }
        }

        // Derive UP/DOWN pool split from total INR pool + multipliers when separate pools aren't shown
        if (poolInr > 0.0 && poolUp <= 0.0 && poolDown <= 0.0 && multUp > 1.0 && multDown > 1.0) {
            val pRaw = 1.0 / multUp
            val qRaw = 1.0 / multDown
            val sum = pRaw + qRaw
            if (sum > 0.0) {
                poolUp = Math.round(poolInr * (pRaw / sum) * 100.0) / 100.0
                poolDown = Math.round(poolInr * (qRaw / sum) * 100.0) / 100.0
            }
        } else if (poolInr <= 0.0 && (poolUp > 0.0 || poolDown > 0.0)) {
            poolInr = poolUp + poolDown
        }

        val finalLive = if (livePrice > 0.0) livePrice else fallbackPrice
        val v5Phase = when {
            sawResults -> "RESULTS"
            sawDueling -> "DUELING"
            sawPredict -> "PREDICT"
            remainingMs in 0L..10_000L && hasMult -> "PREDICT"
            else -> "UNKNOWN"
        }
        val legacyPhase = when (v5Phase) {
            "PREDICT" -> "BID"
            "DUELING" -> "LOCK"
            "RESULTS" -> "RESULTS"
            else -> "UNKNOWN"
        }

        // Infer non-10s tab from countdown timer if node selection isn't exposed by browser/WebView
        val tabSeconds: Int
        if (selectedTabSeconds != 0) {
            tabSeconds = selectedTabSeconds
        } else if (v5Phase == "PREDICT" && remainingMs >= 35_000L) {
            tabSeconds = 60
            tabSource = "TIMER_RANGE"
        } else if (v5Phase == "PREDICT" && remainingMs >= 14_000L) {
            tabSeconds = 30
            tabSource = "TIMER_RANGE"
        } else {
            tabSeconds = 10
        }
        val wrongTab = tabSeconds != 10

        val lockEpochMs = if (v5Phase == "PREDICT" && remainingMs >= 0L) {
            nowWall + remainingMs
        } else {
            0L
        }

        val (resolvedRoundId, isSyntheticId) = resolveRoundIdContinuity(
            explicitRoundId = explicitRoundId,
            v5Phase = v5Phase,
            remainingMs = remainingMs,
            nowWallMs = nowWall
        )

        val synced = detected && finalLive > 0.0 && v5Phase != "UNKNOWN"
        val pkg = items.firstOrNull()?.pkg.orEmpty()

        return JSONObject().apply {
            put("detected", detected)
            put("synced", synced)
            put("ts", nowWall)
            put("pkg", pkg)
            put("price", finalLive)
            put("targetPrice", targetPrice)
            put("settlePrice", targetPrice)
            put("phase", legacyPhase)
            put("v5Phase", v5Phase)
            put("remainingMs", remainingMs)
            put("lockEpochMs", lockEpochMs)
            put("tabSeconds", tabSeconds)
            put("tabSource", tabSource)
            put("wrongTab", wrongTab)
            put("multUp", multUp)
            put("multDown", multDown)
            put("poolInr", poolInr)
            put("poolUp", poolUp)
            put("poolDown", poolDown)
            put("roundId", resolvedRoundId)
            put("syntheticRoundId", isSyntheticId)
            put("recentOutcomes", recentList.joinToString(""))
        }
    }

    private fun resolveRoundIdContinuity(
        explicitRoundId: String,
        v5Phase: String,
        remainingMs: Long,
        nowWallMs: Long
    ): Pair<String, Boolean> {
        synchronized(roundLock) {
            if (explicitRoundId.isNotBlank()) {
                activeRoundId = explicitRoundId
                activeRoundPhase = v5Phase
                if (remainingMs >= 0L) activeRoundLastRemMs = remainingMs
                return Pair(explicitRoundId, false)
            }
            if (v5Phase == "PREDICT") {
                val timerRolledUp = activeRoundLastRemMs in 0L..4_500L && remainingMs >= 6_500L
                val phaseRestarted = activeRoundPhase == "DUELING" || activeRoundPhase == "RESULTS"
                val staleSynth = activeRoundStartedWallMs == 0L || (nowWallMs - activeRoundStartedWallMs) > 35_000L
                if (activeRoundId.isBlank() || phaseRestarted || timerRolledUp || staleSynth) {
                    activeRoundId = "AUTO_${nowWallMs / 1000L}"
                    activeRoundStartedWallMs = nowWallMs
                }
            }
            activeRoundPhase = v5Phase
            if (remainingMs >= 0L) activeRoundLastRemMs = remainingMs
            return Pair(activeRoundId, activeRoundId.startsWith("AUTO_"))
        }
    }

    private fun dispatchPredikObservation(parsed: JSONObject) {
        lastPredikStateJson = parsed.toString()
        lastPredikSeenElapsedMs = SystemClock.elapsedRealtime()

        val px = parsed.optDouble("price", 0.0)
        val legacyPhase = parsed.optString("phase", "UNKNOWN")
        val v5Phase = parsed.optString("v5Phase", "UNKNOWN")
        val remMs = parsed.optLong("remainingMs", -1L)
        val pUp = parsed.optDouble("poolUp", 0.0)
        val pDn = parsed.optDouble("poolDown", 0.0)
        val rId = parsed.optString("roundId", "")
        val tabSec = parsed.optInt("tabSeconds", 10)
        val wrongTab = parsed.optBoolean("wrongTab", false)

        // Drive hot-mode sampling strictly during active 10s PREDICT window near lock
        hotMode.set(v5Phase == "PREDICT" && !wrongTab && remMs in 0L..4_500L)

        // Keep dedicated v5 meta snapshot ready for ControlEngineV5 & VisualSpikeArchive
        lastV5PredikMetaJson = JSONObject().apply {
            put("roundId", rId)
            put("tabSeconds", tabSec)
            put("wrongTab", wrongTab)
            put("phase", v5Phase)
            put("remainingToLockMs", remMs)
            put("lockEpochMs", parsed.optLong("lockEpochMs", 0L))
            put("settlePrice", parsed.optDouble("settlePrice", 0.0))
            put("livePrice", px)
            put("poolInr", parsed.optDouble("poolInr", 0.0))
            put("upMultiplier", parsed.optDouble("multUp", 0.0))
            put("downMultiplier", parsed.optDouble("multDown", 0.0))
            put("recentDots", parsed.optString("recentOutcomes", ""))
            put("synced", parsed.optBoolean("synced", false))
            put("updatedAtMs", parsed.optLong("ts", System.currentTimeMillis()))
        }.toString()

        if (wrongTab) {
            val nowEl = SystemClock.elapsedRealtime()
            if (nowEl - lastTabWarnElapsedMs >= TAB_WARN_COOLDOWN_MS) {
                lastTabWarnElapsedMs = nowEl
                runCatching { onPredikTabWarning?.invoke(tabSec) }
            }
        }

        runCatching {
            onPredikObservation?.invoke(parsed)
        }
        // Safe 6-arg call compatible with Build #34 VALCoreService.kt
        if (VALCoreService.instance != null && px > 0.0) {
            runCatching {
                VALCoreService.updatePredikObservation(px, legacyPhase, remMs, pUp, pDn, rId)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Token & Numeric Extractors
    // -------------------------------------------------------------------------

    private fun isUpToken(low: String): Boolean =
        low == "up" || low.startsWith("up ") || low.startsWith("up\n") || low.startsWith("↑") ||
            low.contains("higher") || (Regex("""\bup\b""").containsMatchIn(low) && !low.contains("down"))

    private fun isDownToken(low: String): Boolean =
        low == "down" || low.startsWith("down ") || low.startsWith("down\n") || low.startsWith("↓") ||
            low.contains("lower") || (Regex("""\bdown\b""").containsMatchIn(low) && !low.contains("up"))

    private fun extractBtcPrice(raw: String): Double {
        // Never mistake ₹/INR pool totals for BTC/USD prices
        if (INR_PREFIX_REGEX.containsMatchIn(raw)) return 0.0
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

    private fun extractInrAmount(raw: String): Double {
        val m = POOL_INR_REGEX.find(raw) ?: return 0.0
        val base = m.groupValues[1].replace(",", "").toDoubleOrNull() ?: return 0.0
        val suffix = m.groupValues[2].lowercase(Locale.US)
        val mult = when (suffix) {
            "k" -> 1_000.0
            "m" -> 1_000_000.0
            else -> 1.0
        }
        val v = base * mult
        return if (v in 1.0..100_000_000.0) v else 0.0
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
