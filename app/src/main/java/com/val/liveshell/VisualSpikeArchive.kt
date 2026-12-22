package com.`val`.liveshell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * VAL OS v5.0 — Dynamic Auto-Detect, Fast Visual Speed Watcher & Continuous Screenshot Archive
 *
 * Strictly implements the sealed v5.0 Master Spec:
 * 1. Dynamic Anchor Auto-Detect (no fixed pixel coordinates):
 *    - Tracks Predik floating window (bright card + green/orange/blue UI accents)
 *      and aggr.trade floating window (dark chart + candle zone + right order-tape strip).
 *    - Supports drag, resize, window swap, and portrait <-> landscape rotation.
 *    - Emits autoDetectChanged(true/false) to drive ScreenKeepAwakeManager directly.
 *    - Safety guards: WRONG_TAB (10s selector check), OBSTRUCTED (sudden occlusion),
 *      and NO_SYNC / STANDBY when either window disappears.
 *    - Includes manual box override & clear backup if app UI/theme changes.
 *
 * 2. Fast Frame-to-Frame Visual Speed Watch (zero LLM, runs in milliseconds):
 *    - Candle Spike Speed (px/sec), spike direction, retraction ratio, auto-scale
 *      cross-check with raw $/sec, double-wick chop flag, and axis/basis jump flag.
 *    - CVD line slope (flat exhaustion vs rising/falling momentum).
 *    - Order-tape scroll speed (row-shift correlation), colour bias (red/green),
 *      and high-luminance glow density (large fills / liquidations even when text clips).
 *
 * 3. Continuous Screenshot Archive (ZERO AUTO-DELETE until ~80% audited edge):
 *    - Saves round-wise cropped frames + split frame + append-only manifest.jsonl
 *      & round_meta.json on a single background executor (zero lag on t - 2s path).
 *    - Never auto-deletes or auto-rotates stored screenshots while edge80Locked == false.
 *    - Exposes storage telemetry + low-space warning only (never silently deletes).
 *    - Stores unified ms clock timestamps (relToLockMs) for ChallengerLabEngine audit.
 */
class VisualSpikeArchive(context: Context) {

    enum class SyncStatus {
        STANDBY_NO_SYNC,
        PREDIK_ONLY,
        AGGR_ONLY,
        WRONG_TAB,
        OBSTRUCTED,
        LIVE_SYNCED
    }

    data class AnchorState(
        val predikDetected: Boolean,
        val aggrDetected: Boolean,
        val manualOverride: Boolean,
        val predikRectNorm: RectF?,
        val aggrRectNorm: RectF?,
        val wrongTab: Boolean,
        val obstructed: Boolean,
        val status: SyncStatus,
        val frameWidth: Int,
        val frameHeight: Int,
        val updatedAtMs: Long
    ) {
        val bothSynced: Boolean
            get() = predikDetected && aggrDetected && !wrongTab && !obstructed

        fun toJson(): JSONObject = JSONObject().apply {
            put("predikDetected", predikDetected)
            put("aggrDetected", aggrDetected)
            put("manualOverride", manualOverride)
            put("bothSynced", bothSynced)
            put("wrongTab", wrongTab)
            put("obstructed", obstructed)
            put("status", status.name)
            put("predikRectNorm", rectToJson(predikRectNorm))
            put("aggrRectNorm", rectToJson(aggrRectNorm))
            put("frameWidth", frameWidth)
            put("frameHeight", frameHeight)
            put("updatedAtMs", updatedAtMs)
        }
    }

    data class PredikMeta(
        val roundId: String = "NO_ROUND",
        val tabSeconds: Int = 10,
        val phase: String = "UNKNOWN",
        val remainingToLockMs: Long = -1L,
        val lockEpochMs: Long = 0L,
        val settlePrice: Double = Double.NaN,
        val livePrice: Double = Double.NaN,
        val poolInr: Double = 0.0,
        val upMultiplier: Double = 0.0,
        val downMultiplier: Double = 0.0,
        val recentDots: String = "",
        val mausam: String = "CLEAR",
        val synced: Boolean = false,
        val updatedAtMs: Long = 0L
    )

    data class RawTelemetry(
        val binancePrice: Double = Double.NaN,
        val rawMoveUsdPerSec: Double = Double.NaN,
        val cvdNow: Double = Double.NaN,
        val cvdDelta1s: Double = Double.NaN,
        val cvdDelta3s: Double = Double.NaN,
        val tapeUsdPerSec: Double = 0.0,
        val updatedAtMs: Long = 0L
    )

    data class FrameAnalysis(
        val anchor: AnchorState,
        val visualSnapshot: ControlEngineV5.VisualSnapshot,
        val frameTag: String,
        val archivedQueued: Boolean,
        val timestampMs: Long
    )

    private data class ArchiveTask(
        val roundId: String,
        val tag: String,
        val timestampMs: Long,
        val relToLockMs: Long,
        val predikBitmap: Bitmap?,
        val aggrBitmap: Bitmap?,
        val splitBitmap: Bitmap?,
        val metaJson: JSONObject
    )

    companion object {
        private const val ARCHIVE_DIR_NAME = "val_v5_archive"
        private const val MANIFEST_NAME = "manifest.jsonl"
        private const val ROUND_META_NAME = "round_meta.json"
        private const val INDEX_FILE_NAME = "archive_index.json"

        // Working sizes for millisecond-fast analysis (no full-HD allocations)
        private const val DETECT_WORK_WIDTH = 320
        private const val AGGR_ANALYSIS_WIDTH = 240
        private const val AGGR_ANALYSIS_HEIGHT = 180
        private const val TAPE_SIG_ROWS = 48
        private const val TAPE_MAX_SHIFT_ROWS = 12

        // Archive cadence (ms) — continuous, denser near spikes & t - 2s lock
        private const val DEFAULT_CAPTURE_INTERVAL_MS = 500L
        private const val HOT_WINDOW_INTERVAL_MS = 220L
        private const val LOW_FREE_SPACE_WARN_BYTES = 1_500L * 1024L * 1024L // 1.5 GB warn only
        private const val RAM_QUEUE_MAX_TASKS = 48
        private const val ANCHOR_RESCAN_INTERVAL_MS = 750L
        private const val MAX_MISSING_SCANS_BEFORE_DROP = 2

        private const val IST_ZONE = "Asia/Kolkata"
        private const val JPEG_QUALITY_CROP = 82
        private const val JPEG_QUALITY_SPLIT = 76

        private fun safeDouble(v: Double): Double = if (v.isFinite()) v else 0.0
        private fun round2(v: Double): Double = Math.round(safeDouble(v) * 100.0) / 100.0
        private fun round4(v: Double): Double = Math.round(safeDouble(v) * 10000.0) / 10000.0

        private fun rectToJson(r: RectF?): Any {
            if (r == null) return JSONObject.NULL
            return JSONObject().apply {
                put("left", round4(r.left.toDouble()))
                put("top", round4(r.top.toDouble()))
                put("right", round4(r.right.toDouble()))
                put("bottom", round4(r.bottom.toDouble()))
            }
        }
    }

    private val appContext: Context = context.applicationContext
    private val lock = Any()
    private val istTz: TimeZone = TimeZone.getTimeZone(IST_ZONE)
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = istTz }

    private val archiveRoot: File = resolveArchiveRoot(appContext)

    // Strictly ZERO auto-delete until live audited ~80% edge is confirmed
    private val autoDeleteEnabled = false
    @Volatile private var edge80Achieved = false
    @Volatile private var archiveEnabled = true
    @Volatile private var saveSplitFrameToo = false
    @Volatile private var captureIntervalMs = DEFAULT_CAPTURE_INTERVAL_MS

    // Listeners
    private val visualListeners = CopyOnWriteArraySet<(ControlEngineV5.VisualSnapshot) -> Unit>()
    private val anchorListeners = CopyOnWriteArraySet<(AnchorState) -> Unit>()
    private val autoDetectBoolListeners = CopyOnWriteArraySet<(Boolean) -> Unit>()

    // Dynamic anchor state
    private var lastFrameW = 0
    private var lastFrameH = 0
    private var lastAnchorScanMs = 0L
    private var missingPredikScans = 0
    private var missingAggrScans = 0
    private var manualPredikRect: RectF? = null
    private var manualAggrRect: RectF? = null
    private var baselinePredikWhite = 0.0
    private var baselineAggrDark = 0.0
    private var lastBothSyncedSent: Boolean? = null

    private var currentAnchor = AnchorState(
        predikDetected = false,
        aggrDetected = false,
        manualOverride = false,
        predikRectNorm = null,
        aggrRectNorm = null,
        wrongTab = false,
        obstructed = false,
        status = SyncStatus.STANDBY_NO_SYNC,
        frameWidth = 0,
        frameHeight = 0,
        updatedAtMs = 0L
    )

    // External metadata mirrors
    private var latestPredikMeta = PredikMeta()
    private var latestRaw = RawTelemetry()
    private var latestVisual = ControlEngineV5.VisualSnapshot()

    // Rolling fast-frame state for candle/CVD/tape velocity
    private var prevAggrTimestampMs = 0L
    private var prevCandleTipY = Double.NaN
    private var prevHistoryCenterY = Double.NaN
    private var baselineCandleTipY = Double.NaN
    private var baselineCandleTsMs = 0L
    private var peakDisplacementPx = 0.0
    private var peakDisplacementSide = ControlEngineV5.Side.NONE
    private var lastSpikeSide = ControlEngineV5.Side.NONE
    private var lastFlipTsMs = 0L
    private var flipCountShort = 0
    private var rollingUsdPerPx = 0.0
    private var prevTapeRowSig: IntArray? = null
    private var lastObservedPhase = ""
    private var lastObservedRoundId = ""
    private var lastArchiveQueuedMs = 0L

    // Archive telemetry (append-only counters; zero deletion)
    private val totalSavedFrames = AtomicLong(0L)
    private val totalSavedBytes = AtomicLong(0L)
    private val totalSavedRounds = AtomicLong(0L)
    private val droppedForOomGuard = AtomicLong(0L)
    private val writeErrors = AtomicLong(0L)
    private val knownRounds = HashSet<String>()
    private val roundDirMap = HashMap<String, File>()
    private val released = AtomicBoolean(false)

    // Single background writer thread (bounded RAM queue ONLY prevents tablet OOM; disk never deletes)
    private val archiveQueue = LinkedBlockingQueue<ArchiveTask>(RAM_QUEUE_MAX_TASKS)
    private val archiveExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(RAM_QUEUE_MAX_TASKS)
    ) { runnable ->
        Thread(runnable, "VAL-VisualArchiveWriter").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    init {
        try {
            if (!archiveRoot.exists()) archiveRoot.mkdirs()
            loadArchiveIndexLocked()
        } catch (_: Throwable) {
        }
    }

    fun addVisualListener(listener: (ControlEngineV5.VisualSnapshot) -> Unit) {
        visualListeners.add(listener)
    }

    fun removeVisualListener(listener: (ControlEngineV5.VisualSnapshot) -> Unit) {
        visualListeners.remove(listener)
    }

    fun addAnchorListener(listener: (AnchorState) -> Unit) {
        anchorListeners.add(listener)
        listener(getAnchorState())
    }

    fun removeAnchorListener(listener: (AnchorState) -> Unit) {
        anchorListeners.remove(listener)
    }

    /**
     * Direct hook for ScreenKeepAwakeManager.setAutoDetected(detected).
     */
    fun addAutoDetectListener(listener: (Boolean) -> Unit) {
        autoDetectBoolListeners.add(listener)
        listener(getAnchorState().bothSynced)
    }

    fun removeAutoDetectListener(listener: (Boolean) -> Unit) {
        autoDetectBoolListeners.remove(listener)
    }

    fun setArchiveEnabled(enabled: Boolean) {
        archiveEnabled = enabled
    }

    fun setSaveSplitFrameToo(enabled: Boolean) {
        saveSplitFrameToo = enabled
    }

    fun setCaptureIntervalMs(intervalMs: Long) {
        captureIntervalMs = intervalMs.coerceIn(150L, 2_000L)
    }

    /**
     * Marks audited ~80% edge milestone status (status flag ONLY; still never auto-deletes).
     */
    fun setEdge80Achieved(achieved: Boolean) {
        edge80Achieved = achieved
    }

    /**
     * Backup manual bounds if Predik or aggr.trade changes theme/UI drastically.
     */
    fun setManualBounds(predikNorm: RectF?, aggrNorm: RectF?) {
        synchronized(lock) {
            manualPredikRect = predikNorm?.let { clampNormRect(it) }
            manualAggrRect = aggrNorm?.let { clampNormRect(it) }
            lastAnchorScanMs = 0L
        }
    }

    fun clearManualBounds() {
        synchronized(lock) {
            manualPredikRect = null
            manualAggrRect = null
            lastAnchorScanMs = 0L
        }
    }

    fun forceRecalibrate() {
        synchronized(lock) {
            lastAnchorScanMs = 0L
            baselinePredikWhite = 0.0
            baselineAggrDark = 0.0
            prevCandleTipY = Double.NaN
            prevHistoryCenterY = Double.NaN
            baselineCandleTipY = Double.NaN
            peakDisplacementPx = 0.0
            prevTapeRowSig = null
        }
    }

    fun updatePredikMeta(meta: PredikMeta) {
        synchronized(lock) {
            latestPredikMeta = meta
        }
    }

    fun updateRawTelemetry(raw: RawTelemetry) {
        synchronized(lock) {
            latestRaw = raw
        }
    }

    fun getAnchorState(): AnchorState = synchronized(lock) { currentAnchor }

    fun getLatestVisualSnapshot(): ControlEngineV5.VisualSnapshot = synchronized(lock) { latestVisual }

    /**
     * Main entry point for every incoming screen capture Bitmap (MediaProjection or AccessibilityService).
     * Never recycles the caller's Bitmap.
     */
    fun ingestFrame(
        frame: Bitmap,
        timestampMs: Long = System.currentTimeMillis(),
        forceArchiveTag: String? = null
    ): FrameAnalysis {
        if (released.get() || frame.isRecycled || frame.width < 64 || frame.height < 64) {
            val snap = getLatestVisualSnapshot()
            return FrameAnalysis(getAnchorState(), snap, "INVALID_FRAME", false, timestampMs)
        }

        val anchorSnapshot: AnchorState
        val predikMeta: PredikMeta
        val raw: RawTelemetry
        val previousBothSynced: Boolean?
        val rotated: Boolean

        synchronized(lock) {
            predikMeta = latestPredikMeta
            raw = latestRaw
            previousBothSynced = lastBothSyncedSent
            rotated = (lastFrameW != 0 && lastFrameH != 0) &&
                (lastFrameW != frame.width || lastFrameH != frame.height)
            if (rotated) {
                lastAnchorScanMs = 0L
                prevCandleTipY = Double.NaN
                prevHistoryCenterY = Double.NaN
                baselineCandleTipY = Double.NaN
                peakDisplacementPx = 0.0
                prevTapeRowSig = null
            }
            lastFrameW = frame.width
            lastFrameH = frame.height
        }

        // 1. Dynamic Anchor Auto-Detect (periodically re-scanned or immediately on rotation)
        val shouldRescan = synchronized(lock) {
            rotated ||
                lastAnchorScanMs == 0L ||
                !currentAnchor.bothSynced ||
                (timestampMs - lastAnchorScanMs) >= ANCHOR_RESCAN_INTERVAL_MS
        }

        anchorSnapshot = if (shouldRescan) {
            val detected = detectAnchorsAndGuards(frame, predikMeta, timestampMs)
            synchronized(lock) {
                currentAnchor = detected
                lastAnchorScanMs = timestampMs
                lastBothSyncedSent = detected.bothSynced
            }
            detected
        } else {
            val refreshed = synchronized(lock) {
                val base = currentAnchor
                val tabWrong = predikMeta.synced && predikMeta.tabSeconds != 10
                val nextStatus = resolveStatus(base.predikDetected, base.aggrDetected, tabWrong, base.obstructed)
                val updated = base.copy(wrongTab = tabWrong, status = nextStatus, updatedAtMs = timestampMs)
                currentAnchor = updated
                lastBothSyncedSent = updated.bothSynced
                updated
            }
            refreshed
        }

        // Notify auto-detect listeners immediately on change (drives ScreenKeepAwakeManager)
        if (previousBothSynced == null || previousBothSynced != anchorSnapshot.bothSynced) {
            for (l in autoDetectBoolListeners) {
                try {
                    l(anchorSnapshot.bothSynced)
                } catch (_: Throwable) {
                }
            }
        }
        for (l in anchorListeners) {
            try {
                l(anchorSnapshot)
            } catch (_: Throwable) {
            }
        }

        // 2. Fast Aggr.trade Crop Analysis (spike speed, retraction, CVD slope, tape velocity)
        val aggrRectPx = anchorSnapshot.aggrRectNorm?.let { denormalizeRect(it, frame.width, frame.height) }
        val predikRectPx = anchorSnapshot.predikRectNorm?.let { denormalizeRect(it, frame.width, frame.height) }

        val visualSnapshot = if (anchorSnapshot.aggrDetected && aggrRectPx != null && !anchorSnapshot.obstructed) {
            analyzeAggrCrop(frame, aggrRectPx, anchorSnapshot, raw, timestampMs)
        } else {
            ControlEngineV5.VisualSnapshot(
                available = false,
                predikSynced = anchorSnapshot.predikDetected,
                aggrSynced = anchorSnapshot.aggrDetected,
                wrongTab = anchorSnapshot.wrongTab,
                obstructed = anchorSnapshot.obstructed,
                updatedAtMs = timestampMs
            )
        }

        synchronized(lock) {
            latestVisual = visualSnapshot
        }
        for (l in visualListeners) {
            try {
                l(visualSnapshot)
            } catch (_: Throwable) {
            }
        }

        // 3. Continuous Zero-Auto-Delete Archive Scheduling
        val frameTag = chooseFrameTag(forceArchiveTag, anchorSnapshot, predikMeta, visualSnapshot, timestampMs)
        val queued = if (archiveEnabled && shouldArchiveFrame(forceArchiveTag, anchorSnapshot, predikMeta, visualSnapshot, timestampMs)) {
            enqueueArchiveTask(
                src = frame,
                predikRectPx = predikRectPx,
                aggrRectPx = aggrRectPx,
                anchor = anchorSnapshot,
                meta = predikMeta,
                raw = raw,
                visual = visualSnapshot,
                tag = frameTag,
                timestampMs = timestampMs
            )
        } else {
            false
        }

        return FrameAnalysis(
            anchor = anchorSnapshot,
            visualSnapshot = visualSnapshot,
            frameTag = frameTag,
            archivedQueued = queued,
            timestampMs = timestampMs
        )
    }

    /**
     * Appends final real Predik round outcome to the round's archive metadata.
     * NEVER deletes any screenshots.
     */
    fun markRoundOutcome(
        roundId: String,
        outcome: String,
        lockPrice: Double,
        settlePrice: Double,
        predSide: String,
        mausam: String,
        settledAtMs: Long = System.currentTimeMillis()
    ) {
        if (roundId.isBlank() || released.get()) return
        try {
            archiveExecutor.execute {
                try {
                    val dir = synchronized(lock) { roundDirMap[roundId] } ?: findRoundDirOnDisk(roundId) ?: return@execute
                    val metaFile = File(dir, ROUND_META_NAME)
                    val obj = if (metaFile.exists()) {
                        try {
                            JSONObject(metaFile.readText())
                        } catch (_: Throwable) {
                            JSONObject()
                        }
                    } else {
                        JSONObject()
                    }
                    obj.put("roundId", roundId)
                    obj.put("outcome", outcome)
                    obj.put("predSide", predSide)
                    obj.put("lockPrice", round2(lockPrice))
                    obj.put("settlePrice", round2(settlePrice))
                    obj.put("moveUsd", round2(settlePrice - lockPrice))
                    obj.put("mausam", mausam)
                    obj.put("settledAtMs", settledAtMs)
                    obj.put("autoDeleteDisabled", true)
                    atomicWriteText(metaFile, obj.toString())

                    val manifest = File(dir, MANIFEST_NAME)
                    val evt = JSONObject().apply {
                        put("type", "OUTCOME")
                        put("roundId", roundId)
                        put("outcome", outcome)
                        put("predSide", predSide)
                        put("lockPrice", round2(lockPrice))
                        put("settlePrice", round2(settlePrice))
                        put("moveUsd", round2(settlePrice - lockPrice))
                        put("mausam", mausam)
                        put("tsMs", settledAtMs)
                    }
                    FileOutputStream(manifest, true).use { fos ->
                        fos.write((evt.toString() + "\n").toByteArray(Charsets.UTF_8))
                    }
                } catch (_: Throwable) {
                    writeErrors.incrementAndGet()
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    /**
     * Storage telemetry (zero auto-delete; reports free space warning only).
     */
    fun getStorageReportJson(): String {
        val freeBytes = try {
            val stat = StatFs(archiveRoot.absolutePath)
            stat.availableBytes
        } catch (_: Throwable) {
            -1L
        }
        val lowSpaceWarn = freeBytes in 0L until LOW_FREE_SPACE_WARN_BYTES
        val anchor = getAnchorState()
        return JSONObject().apply {
            put("archivePath", archiveRoot.absolutePath)
            put("archiveEnabled", archiveEnabled)
            put("autoDeleteEnabled", autoDeleteEnabled) // Always false
            put("edge80Achieved", edge80Achieved)
            put("savedRounds", totalSavedRounds.get())
            put("savedFrames", totalSavedFrames.get())
            put("savedBytes", totalSavedBytes.get())
            put("savedMb", round2(totalSavedBytes.get() / (1024.0 * 1024.0)))
            put("freeBytes", freeBytes)
            put("freeGb", if (freeBytes >= 0L) round2(freeBytes / (1024.0 * 1024.0 * 1024.0)) else -1.0)
            put("lowSpaceWarning", lowSpaceWarn)
            put("queueDepth", archiveExecutor.queue.size)
            put("droppedForOomGuard", droppedForOomGuard.get())
            put("writeErrors", writeErrors.get())
            put("anchor", anchor.toJson())
        }.toString()
    }

    /**
     * Reads compact round-level fingerprints from archive for similarity audit & Challenger Lab.
     */
    fun getRecentArchivedRounds(maxRounds: Int = 100): JSONArray {
        val out = JSONArray()
        val limit = maxRounds.coerceIn(1, 1000)
        try {
            val dayDirs = archiveRoot.listFiles { f -> f.isDirectory && f.name.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) }
                ?.sortedByDescending { it.name } ?: return out
            for (day in dayDirs) {
                val rDirs = day.listFiles { f -> f.isDirectory && f.name.startsWith("round_") }
                    ?.sortedByDescending { it.lastModified() } ?: continue
                for (rDir in rDirs) {
                    val meta = File(rDir, ROUND_META_NAME)
                    if (!meta.exists()) continue
                    try {
                        val obj = JSONObject(meta.readText())
                        obj.put("folderPath", rDir.absolutePath)
                        out.put(obj)
                        if (out.length() >= limit) return out
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        try {
            synchronized(lock) {
                saveArchiveIndexLocked()
            }
            archiveExecutor.shutdown()
            archiveExecutor.awaitTermination(3L, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        } finally {
            visualListeners.clear()
            anchorListeners.clear()
            autoDetectBoolListeners.clear()
        }
    }

    // -------------------------------------------------------------------------
    // Dynamic Anchor Auto-Detection (Predik + aggr.trade)
    // -------------------------------------------------------------------------

    private fun detectAnchorsAndGuards(
        frame: Bitmap,
        predikMeta: PredikMeta,
        timestampMs: Long
    ): AnchorState {
        val fw = frame.width
        val fh = frame.height
        val scale = DETECT_WORK_WIDTH.toFloat() / fw.toFloat()
        val w = DETECT_WORK_WIDTH
        val h = Math.max(48, Math.round(fh * scale))

        val work = if (fw != w || fh != h) {
            Bitmap.createScaledBitmap(frame, w, h, true)
        } else {
            frame
        }

        return try {
            val pixels = IntArray(w * h)
            work.getPixels(pixels, 0, w, 0, 0, w, h)

            // Column feature arrays for fast window segmentation
            val colWhite = FloatArray(w)
            val colDark = FloatArray(w)
            val colGreen = FloatArray(w)
            val colOrangeRed = FloatArray(w)
            val colBlue = FloatArray(w)

            for (x in 0 until w) {
                var cW = 0
                var cD = 0
                var cG = 0
                var cOR = 0
                var cB = 0
                for (y in 0 until h) {
                    val p = pixels[y * w + x]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    if (r >= 220 && g >= 220 && b >= 220) {
                        cW++
                    } else if (r <= 58 && g <= 58 && b <= 72) {
                        cD++
                    }
                    if (g - r >= 28 && g - b >= 14 && g >= 95) cG++
                    if (r >= 175 && r - g >= 40 && r - b >= 45) cOR++
                    if (b >= 150 && b - r >= 45 && b - g >= 18) cB++
                }
                val invH = 1.0f / h
                colWhite[x] = cW * invH
                colDark[x] = cD * invH
                colGreen[x] = cG * invH
                colOrangeRed[x] = cOR * invH
                colBlue[x] = cB * invH
            }

            val manualP: RectF?
            val manualA: RectF?
            synchronized(lock) {
                manualP = manualPredikRect
                manualA = manualAggrRect
            }

            // Detect Predik window (bright card containing green 10s/UP + orange/red Predict/DOWN + blue Live)
            val predikCand = manualP ?: findPredikWindow(pixels, w, h, colWhite, colGreen, colOrangeRed, colBlue)
            // Detect aggr.trade window (dark chart block containing green/red candle + right tape strip)
            val aggrCand = manualA ?: findAggrWindow(pixels, w, h, colDark, colGreen, colOrangeRed, predikCand)

            var predikOk = predikCand != null
            var aggrOk = aggrCand != null

            // Hysteresis against brief flicker
            val stabilizedPredik: RectF?
            val stabilizedAggr: RectF?
            synchronized(lock) {
                if (predikOk) {
                    missingPredikScans = 0
                    stabilizedPredik = predikCand
                } else {
                    missingPredikScans++
                    if (missingPredikScans < MAX_MISSING_SCANS_BEFORE_DROP && currentAnchor.predikRectNorm != null) {
                        predikOk = true
                        stabilizedPredik = currentAnchor.predikRectNorm
                    } else {
                        stabilizedPredik = null
                    }
                }

                if (aggrOk) {
                    missingAggrScans = 0
                    stabilizedAggr = aggrCand
                } else {
                    missingAggrScans++
                    if (missingAggrScans < MAX_MISSING_SCANS_BEFORE_DROP && currentAnchor.aggrRectNorm != null) {
                        aggrOk = true
                        stabilizedAggr = currentAnchor.aggrRectNorm
                    } else {
                        stabilizedAggr = null
                    }
                }
            }

            // Wrong-tab guard (Accessibility metadata primary + visual green pill fallback)
            val wrongTabByMeta = predikMeta.synced && predikMeta.tabSeconds != 10
            val wrongTabByVisual = if (!predikMeta.synced && predikOk && stabilizedPredik != null) {
                detectWrongTabVisual(pixels, w, h, stabilizedPredik)
            } else {
                false
            }
            val wrongTab = wrongTabByMeta || wrongTabByVisual

            // Obstruction guard (sudden drop in white Predik card or dark aggr chart visibility)
            var obstructed = false
            if (predikOk && stabilizedPredik != null) {
                val curWhite = regionColorRatio(pixels, w, h, stabilizedPredik, isWhite = true)
                synchronized(lock) {
                    if (baselinePredikWhite <= 0.01 && curWhite >= 0.45) {
                        baselinePredikWhite = curWhite
                    } else if (curWhite > baselinePredikWhite) {
                        baselinePredikWhite = baselinePredikWhite * 0.8 + curWhite * 0.2
                    }
                    if (baselinePredikWhite >= 0.45 && curWhite < baselinePredikWhite * 0.42) {
                        obstructed = true
                    }
                }
            }
            if (aggrOk && stabilizedAggr != null) {
                val curDark = regionColorRatio(pixels, w, h, stabilizedAggr, isWhite = false)
                synchronized(lock) {
                    if (baselineAggrDark <= 0.01 && curDark >= 0.35) {
                        baselineAggrDark = curDark
                    } else if (curDark > baselineAggrDark) {
                        baselineAggrDark = baselineAggrDark * 0.8 + curDark * 0.2
                    }
                    if (baselineAggrDark >= 0.35 && curDark < baselineAggrDark * 0.40) {
                        obstructed = true
                    }
                }
            }

            val status = resolveStatus(predikOk, aggrOk, wrongTab, obstructed)
            AnchorState(
                predikDetected = predikOk,
                aggrDetected = aggrOk,
                manualOverride = manualP != null || manualA != null,
                predikRectNorm = stabilizedPredik,
                aggrRectNorm = stabilizedAggr,
                wrongTab = wrongTab,
                obstructed = obstructed,
                status = status,
                frameWidth = fw,
                frameHeight = fh,
                updatedAtMs = timestampMs
            )
        } finally {
            if (work !== frame && !work.isRecycled) work.recycle()
        }
    }

    private fun findPredikWindow(
        pixels: IntArray,
        w: Int,
        h: Int,
        colWhite: FloatArray,
        colGreen: FloatArray,
        colOrangeRed: FloatArray,
        colBlue: FloatArray
    ): RectF? {
        // Find widest contiguous column band with strong white density + UI accent signatures
        val minBandW = Math.max(24, w / 6)
        var bestStart = -1
        var bestEnd = -1
        var bestScore = 0f

        var x = 0
        while (x < w) {
            if (colWhite[x] >= 0.42f) {
                val start = x
                var sumG = 0f
                var sumOR = 0f
                var sumB = 0f
                var sumW = 0f
                while (x < w && colWhite[x] >= 0.34f) {
                    sumW += colWhite[x]
                    sumG += colGreen[x]
                    sumOR += colOrangeRed[x]
                    sumB += colBlue[x]
                    x++
                }
                val end = x - 1
                val bandW = end - start + 1
                if (bandW >= minBandW) {
                    val hasGreen = sumG >= 0.55f
                    val hasOrangeRed = sumOR >= 0.35f
                    val hasBlue = sumB >= 0.12f
                    if (hasGreen && hasOrangeRed) {
                        val score = sumW + sumG * 6f + sumOR * 6f + (if (hasBlue) 4f else 0f)
                        if (score > bestScore) {
                            bestScore = score
                            bestStart = start
                            bestEnd = end
                        }
                    }
                }
            } else {
                x++
            }
        }

        if (bestStart < 0 || bestEnd <= bestStart) return null

        // Refine vertical bounds inside detected column band
        var top = h
        var bottom = -1
        for (y in 0 until h) {
            var whitePx = 0
            val bandW = bestEnd - bestStart + 1
            for (cx in bestStart..bestEnd) {
                val p = pixels[y * w + cx]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (r >= 210 && g >= 210 && b >= 210) whitePx++
            }
            if (whitePx >= bandW * 0.52f) {
                if (y < top) top = y
                bottom = y
            }
        }
        if (bottom - top < h / 3) return null

        return clampNormRect(
            RectF(
                bestStart.toFloat() / w,
                top.toFloat() / h,
                (bestEnd + 1).toFloat() / w,
                (bottom + 1).toFloat() / h
            )
        )
    }

    private fun findAggrWindow(
        pixels: IntArray,
        w: Int,
        h: Int,
        colDark: FloatArray,
        colGreen: FloatArray,
        colOrangeRed: FloatArray,
        predikRect: RectF?
    ): RectF? {
        val minBandW = Math.max(32, w / 4)
        var bestStart = -1
        var bestEnd = -1
        var bestScore = 0f

        var x = 0
        while (x < w) {
            // Skip columns dominated by Predik card when found
            val normX = x.toFloat() / w
            val inPredik = predikRect != null && normX >= predikRect.left + 0.02f && normX <= predikRect.right - 0.02f
            if (!inPredik && colDark[x] >= 0.30f) {
                val start = x
                var sumD = 0f
                var sumG = 0f
                var sumOR = 0f
                while (x < w) {
                    val nx = x.toFloat() / w
                    val hitP = predikRect != null && nx >= predikRect.left + 0.02f && nx <= predikRect.right - 0.02f
                    if (hitP || (colDark[x] < 0.20f && colGreen[x] < 0.06f && colOrangeRed[x] < 0.06f)) break
                    sumD += colDark[x]
                    sumG += colGreen[x]
                    sumOR += colOrangeRed[x]
                    x++
                }
                val end = x - 1
                val bandW = end - start + 1
                if (bandW >= minBandW) {
                    val score = sumD * 2f + sumG * 5f + sumOR * 5f
                    if (score > bestScore && (sumG + sumOR) >= 0.45f) {
                        bestScore = score
                        bestStart = start
                        bestEnd = end
                    }
                }
            } else {
                x++
            }
        }

        if (bestStart < 0 || bestEnd <= bestStart) return null

        // Refine vertical bounds inside dark chart + tape band
        var top = h
        var bottom = -1
        val bandW = bestEnd - bestStart + 1
        for (y in 0 until h) {
            var darkOrTape = 0
            for (cx in bestStart..bestEnd) {
                val p = pixels[y * w + cx]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val isDark = r <= 62 && g <= 62 && b <= 78
                val isTape = (g - r >= 25 && g >= 90) || (r - g >= 35 && r >= 120)
                if (isDark || isTape) darkOrTape++
            }
            if (darkOrTape >= bandW * 0.42f) {
                if (y < top) top = y
                bottom = y
            }
        }
        if (bottom - top < h / 4) return null

        return clampNormRect(
            RectF(
                bestStart.toFloat() / w,
                top.toFloat() / h,
                (bestEnd + 1).toFloat() / w,
                (bottom + 1).toFloat() / h
            )
        )
    }

    /**
     * Checks the 10s / 30s / 60s pill row inside Predik's top 26%:
     * If green pill sits exclusively in the right half (30s/60s) with none on the left (10s),
     * flags potential WRONG_TAB.
     */
    private fun detectWrongTabVisual(pixels: IntArray, w: Int, h: Int, rect: RectF): Boolean {
        val x0 = (rect.left * w).toInt().coerceIn(0, w - 1)
        val x1 = (rect.right * w).toInt().coerceIn(x0 + 1, w)
        val y0 = ((rect.top + rect.height() * 0.08f) * h).toInt().coerceIn(0, h - 1)
        val y1 = ((rect.top + rect.height() * 0.24f) * h).toInt().coerceIn(y0 + 1, h)
        val midX = x0 + ((x1 - x0) * 0.60f).toInt()
        var leftGreen = 0
        var rightGreen = 0
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                val p = pixels[y * w + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (g - r >= 35 && g - b >= 20 && g >= 120) {
                    if (x < midX) leftGreen++ else rightGreen++
                }
            }
        }
        return rightGreen >= 25 && leftGreen < 6
    }

    private fun regionColorRatio(pixels: IntArray, w: Int, h: Int, rect: RectF, isWhite: Boolean): Double {
        val x0 = (rect.left * w).toInt().coerceIn(0, w - 1)
        val x1 = (rect.right * w).toInt().coerceIn(x0 + 1, w)
        val y0 = (rect.top * h).toInt().coerceIn(0, h - 1)
        val y1 = (rect.bottom * h).toInt().coerceIn(y0 + 1, h)
        var hits = 0
        var total = 0
        for (y in y0 until y1 step 2) {
            for (x in x0 until x1 step 2) {
                val p = pixels[y * w + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                total++
                if (isWhite) {
                    if (r >= 210 && g >= 210 && b >= 210) hits++
                } else {
                    if (r <= 62 && g <= 62 && b <= 78) hits++
                }
            }
        }
        return if (total > 0) hits.toDouble() / total else 0.0
    }

    private fun resolveStatus(
        predikOk: Boolean,
        aggrOk: Boolean,
        wrongTab: Boolean,
        obstructed: Boolean
    ): SyncStatus = when {
        !predikOk && !aggrOk -> SyncStatus.STANDBY_NO_SYNC
        predikOk && !aggrOk -> SyncStatus.PREDIK_ONLY
        !predikOk && aggrOk -> SyncStatus.AGGR_ONLY
        wrongTab -> SyncStatus.WRONG_TAB
        obstructed -> SyncStatus.OBSTRUCTED
        else -> SyncStatus.LIVE_SYNCED
    }

    // -------------------------------------------------------------------------
    // Fast Crop-Zone Visual Analysis (Candle Speed, Retraction, CVD, Order Tape)
    // -------------------------------------------------------------------------

    private fun analyzeAggrCrop(
        frame: Bitmap,
        aggrRect: Rect,
        anchor: AnchorState,
        raw: RawTelemetry,
        timestampMs: Long
    ): ControlEngineV5.VisualSnapshot {
        val rawCrop = safeCrop(frame, aggrRect) ?: return ControlEngineV5.VisualSnapshot(
            available = false,
            predikSynced = anchor.predikDetected,
            aggrSynced = anchor.aggrDetected,
            wrongTab = anchor.wrongTab,
            obstructed = anchor.obstructed,
            updatedAtMs = timestampMs
        )
        val scaled = Bitmap.createScaledBitmap(rawCrop, AGGR_ANALYSIS_WIDTH, AGGR_ANALYSIS_HEIGHT, true)
        if (rawCrop !== frame && !rawCrop.isRecycled) rawCrop.recycle()

        return try {
            val w = AGGR_ANALYSIS_WIDTH
            val h = AGGR_ANALYSIS_HEIGHT
            val px = IntArray(w * h)
            scaled.getPixels(px, 0, w, 0, 0, w, h)

            // Logical sub-zones inside aggr.trade window
            val plotX0 = (w * 0.04f).toInt()
            val plotX1 = (w * 0.72f).toInt()
            val plotY0 = (h * 0.16f).toInt()
            val plotY1 = (h * 0.78f).toInt()
            val activeX0 = plotX0 + ((plotX1 - plotX0) * 0.56f).toInt()
            val histX1 = plotX0 + ((plotX1 - plotX0) * 0.50f).toInt()

            // 1. Candle plot vertical centroids + wick geometry
            var activeSumY = 0.0
            var activeCount = 0
            var histSumY = 0.0
            var histCount = 0
            var colWithDoubleWick = 0
            var activeColsInspected = 0

            for (x in plotX0 until plotX1) {
                var colTop = -1
                var colBot = -1
                var colColored = 0
                for (y in plotY0 until plotY1) {
                    val c = px[y * w + x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val isBull = g - r >= 22 && g - b >= 10 && g >= 85
                    val isBear = r - g >= 28 && r - b >= 20 && r >= 105
                    if (isBull || isBear) {
                        colColored++
                        if (colTop < 0) colTop = y
                        colBot = y
                        if (x >= activeX0) {
                            activeSumY += y
                            activeCount++
                        } else if (x <= histX1) {
                            histSumY += y
                            histCount++
                        }
                    }
                }
                if (x >= activeX0 && colColored > 0) {
                    activeColsInspected++
                    val span = colBot - colTop + 1
                    val fillDensity = colColored.toDouble() / Math.max(1, span)
                    // Thin elongated wick extensions top & bottom on active columns
                    if (span >= 22 && fillDensity <= 0.42) {
                        colWithDoubleWick++
                    }
                }
            }

            val currTipY = if (activeCount > 0) activeSumY / activeCount else Double.NaN
            val currHistY = if (histCount > 0) histSumY / histCount else Double.NaN

            // 2. CVD slope from lower green/teal trace pixels
            val cvdY0 = (h * 0.56f).toInt()
            val cvdY1 = (h * 0.94f).toInt()
            val cvdXs = ArrayList<Double>(64)
            val cvdYs = ArrayList<Double>(64)
            for (x in plotX0 until plotX1 step 3) {
                var sumY = 0.0
                var cnt = 0
                for (y in cvdY0 until cvdY1) {
                    val c = px[y * w + x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    if (g >= 70 && g - r >= 14 && g >= b - 8) {
                        sumY += y
                        cnt++
                    }
                }
                if (cnt > 0) {
                    cvdXs.add(x.toDouble())
                    cvdYs.add(sumY / cnt)
                }
            }
            val cvdSlope = computeNormalizedSlope(cvdXs, cvdYs, Math.max(1, cvdY1 - cvdY0))

            // 3. Order-tape right strip: colour bias, glow density & downward scroll velocity
            val tapeX0 = (w * 0.78f).toInt()
            val tapeX1 = (w * 0.99f).toInt()
            val tapeY0 = (h * 0.08f).toInt()
            val tapeY1 = (h * 0.95f).toInt()
            var tapeGreen = 0
            var tapeRed = 0
            var tapeGlow = 0
            var tapeTotal = 0
            val rowSig = IntArray(TAPE_SIG_ROWS)

            for (ri in 0 until TAPE_SIG_ROWS) {
                val y = tapeY0 + (ri * (tapeY1 - tapeY0)) / TAPE_SIG_ROWS
                var rGreen = 0
                var rRed = 0
                var rLum = 0
                var rCnt = 0
                for (x in tapeX0 until tapeX1) {
                    val c = px[y * w + x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    tapeTotal++
                    rCnt++
                    val lum = (r * 3 + g * 6 + b) / 10
                    rLum += lum
                    if (g - r >= 24 && g >= 85) {
                        tapeGreen++
                        rGreen++
                    } else if (r - g >= 28 && r >= 100) {
                        tapeRed++
                        rRed++
                    }
                    if ((g >= 200 && r >= 145) || (r >= 220 && g >= 135) || lum >= 210) {
                        tapeGlow++
                    }
                }
                val biasBucket = when {
                    rGreen > rRed + 2 -> 1
                    rRed > rGreen + 2 -> 2
                    else -> 0
                }
                val avgLum = if (rCnt > 0) rLum / rCnt else 0
                rowSig[ri] = (biasBucket shl 8) or (avgLum and 0xFF)
            }

            val tapeColorBias = if (tapeGreen + tapeRed > 0) {
                (tapeGreen - tapeRed).toDouble() / (tapeGreen + tapeRed).toDouble()
            } else {
                0.0
            }
            val tapeGlowDensity = if (tapeTotal > 0) tapeGlow.toDouble() / tapeTotal.toDouble() else 0.0

            // 4. Frame-to-frame velocities & spike/retraction/jump guards
            var spikeSide = ControlEngineV5.Side.NONE
            var spikeSpeedPxPerSec = 0.0
            var normMoveUsdPerSec = 0.0
            var retraceRatio = 0.0
            var tapeScrollNorm = 0.0
            var doubleWickFlag = false
            var axisJumpFlag = false

            synchronized(lock) {
                val dtMs = if (prevAggrTimestampMs > 0L) timestampMs - prevAggrTimestampMs else 0L
                val dtSec = if (dtMs in 40L..2_500L) dtMs / 1000.0 else 0.0

                // Tape scroll speed via downward row-shift correlation
                val prevSig = prevTapeRowSig
                if (prevSig != null && dtSec > 0.0) {
                    val shiftRows = estimateDownwardShift(prevSig, rowSig)
                    val rowsPerSec = shiftRows / dtSec
                    tapeScrollNorm = (rowsPerSec / 14.0).coerceIn(0.0, 3.0)
                }
                prevTapeRowSig = rowSig

                // Global history axis jump check (32314.mp4 @ 00:34 pattern)
                if (prevHistoryCenterY.isFinite() && currHistY.isFinite() && dtSec > 0.0) {
                    val histShift = Math.abs(currHistY - prevHistoryCenterY)
                    val plotH = Math.max(1, plotY1 - plotY0).toDouble()
                    if (histShift > plotH * 0.14) {
                        axisJumpFlag = true
                    }
                }
                prevHistoryCenterY = currHistY

                // Candle tip velocity (Y smaller = UP)
                if (prevCandleTipY.isFinite() && currTipY.isFinite() && dtSec > 0.0) {
                    val dy = prevCandleTipY - currTipY
                    val speedPx = Math.abs(dy) / dtSec
                    // Convert analysis pixels back to actual window pixel scale
                    val scaleY = aggrRect.height().toDouble() / h.toDouble()
                    spikeSpeedPxPerSec = speedPx * scaleY
                    spikeSide = when {
                        dy > 1.2 -> ControlEngineV5.Side.UP
                        dy < -1.2 -> ControlEngineV5.Side.DOWN
                        else -> lastSpikeSide
                    }

                    // Track rapid direction flips for double-wick visual chop
                    if (spikeSide != ControlEngineV5.Side.NONE &&
                        lastSpikeSide != ControlEngineV5.Side.NONE &&
                        spikeSide != lastSpikeSide &&
                        Math.abs(dy) >= 2.5
                    ) {
                        if (timestampMs - lastFlipTsMs <= 1_300L) {
                            flipCountShort++
                        } else {
                            flipCountShort = 1
                        }
                        lastFlipTsMs = timestampMs
                    }
                    lastSpikeSide = spikeSide

                    // Baseline + peak displacement for retraction ratio (reset every 2.8s)
                    if (!baselineCandleTipY.isFinite() || (timestampMs - baselineCandleTsMs) > 2_800L) {
                        baselineCandleTipY = prevCandleTipY
                        baselineCandleTsMs = timestampMs
                        peakDisplacementPx = 0.0
                        peakDisplacementSide = ControlEngineV5.Side.NONE
                    }
                    val dispFromBase = baselineCandleTipY - currTipY
                    val absDisp = Math.abs(dispFromBase)
                    if (absDisp > peakDisplacementPx) {
                        peakDisplacementPx = absDisp
                        peakDisplacementSide = if (dispFromBase > 0) ControlEngineV5.Side.UP else ControlEngineV5.Side.DOWN
                    }
                    if (peakDisplacementPx >= 3.0) {
                        val currentAlongPeak = when (peakDisplacementSide) {
                            ControlEngineV5.Side.UP -> dispFromBase
                            ControlEngineV5.Side.DOWN -> -dispFromBase
                            ControlEngineV5.Side.NONE -> 0.0
                        }
                        retraceRatio = ((peakDisplacementPx - currentAlongPeak) / peakDisplacementPx).coerceIn(0.0, 1.0)
                    }

                    // Cross-check auto-scale pixels/sec with raw Binance $/sec
                    if (raw.rawMoveUsdPerSec.isFinite() && Math.abs(raw.rawMoveUsdPerSec) >= 0.5 && spikeSpeedPxPerSec >= 5.0) {
                        val instantUsdPerPx = Math.abs(raw.rawMoveUsdPerSec) / spikeSpeedPxPerSec
                        rollingUsdPerPx = if (rollingUsdPerPx <= 0.0) {
                            instantUsdPerPx
                        } else {
                            rollingUsdPerPx * 0.75 + instantUsdPerPx * 0.25
                        }
                        normMoveUsdPerSec = Math.abs(raw.rawMoveUsdPerSec)
                    } else if (rollingUsdPerPx > 0.0) {
                        normMoveUsdPerSec = spikeSpeedPxPerSec * rollingUsdPerPx
                    }
                }

                // Double-wick visual chop = thin double-sided candles OR rapid flip-flops
                val wickRatio = if (activeColsInspected > 0) {
                    colWithDoubleWick.toDouble() / activeColsInspected.toDouble()
                } else {
                    0.0
                }
                doubleWickFlag = wickRatio >= 0.35 || flipCountShort >= 3

                prevCandleTipY = currTipY
                prevAggrTimestampMs = timestampMs
            }

            ControlEngineV5.VisualSnapshot(
                available = true,
                predikSynced = anchor.predikDetected,
                aggrSynced = anchor.aggrDetected,
                wrongTab = anchor.wrongTab,
                obstructed = anchor.obstructed,
                visualSpikeSide = spikeSide,
                visualSpikeSpeedPxPerSec = round2(spikeSpeedPxPerSec),
                visualNormalizedMoveUsdPerSec = round2(normMoveUsdPerSec),
                visualRetractionRatio = round4(retraceRatio),
                visualCvdSlope = round4(cvdSlope),
                tapeScrollSpeedNorm = round2(tapeScrollNorm),
                tapeColorBias = round2(tapeColorBias),
                tapeGlowDensity = round4(tapeGlowDensity),
                doubleWickVisualFlag = doubleWickFlag,
                visualAxisJumpFlag = axisJumpFlag,
                updatedAtMs = timestampMs
            )
        } finally {
            if (!scaled.isRecycled) scaled.recycle()
        }
    }

    private fun estimateDownwardShift(prev: IntArray, curr: IntArray): Int {
        val n = Math.min(prev.size, curr.size)
        if (n < 16) return 0
        var bestShift = 0
        var bestErr = Double.MAX_VALUE
        for (shift in 0..TAPE_MAX_SHIFT_ROWS) {
            val count = n - shift
            if (count < 12) continue
            var errSum = 0.0
            for (i in 0 until count) {
                val pBias = (prev[i] shr 8) and 0xFF
                val cBias = (curr[i + shift] shr 8) and 0xFF
                val pLum = prev[i] and 0xFF
                val cLum = curr[i + shift] and 0xFF
                errSum += Math.abs(pLum - cLum) + (if (pBias != cBias) 28 else 0)
            }
            val meanErr = errSum / count
            // Tiny tie-break preference for shift 0 when tape is truly still
            val penalized = meanErr + (if (shift > 0) 0.4 else 0.0)
            if (penalized < bestErr) {
                bestErr = penalized
                bestShift = shift
            }
        }
        return bestShift
    }

    private fun computeNormalizedSlope(xs: List<Double>, ys: List<Double>, heightPx: Int): Double {
        val n = xs.size
        if (n < 3 || heightPx <= 0) return 0.0
        var sumX = 0.0
        var sumY = 0.0
        for (i in 0 until n) {
            sumX += xs[i]
            sumY += ys[i]
        }
        val meanX = sumX / n
        val meanY = sumY / n
        var num = 0.0
        var den = 0.0
        for (i in 0 until n) {
            val dx = xs[i] - meanX
            // Flip sign: screen Y decreasing means CVD rising
            num += dx * (meanY - ys[i])
            den += dx * dx
        }
        if (den <= 1e-6) return 0.0
        val slopePxPerPx = num / den
        val spanX = Math.max(1.0, xs.last() - xs.first())
        return ((slopePxPerPx * spanX) / heightPx.toDouble()).coerceIn(-2.0, 2.0)
    }

    // -------------------------------------------------------------------------
    // Continuous Zero-Auto-Delete Archive Writer
    // -------------------------------------------------------------------------

    private fun chooseFrameTag(
        forced: String?,
        anchor: AnchorState,
        meta: PredikMeta,
        vis: ControlEngineV5.VisualSnapshot,
        timestampMs: Long
    ): String {
        if (!forced.isNullOrBlank()) return forced.uppercase(Locale.US)
        if (!anchor.bothSynced) return anchor.status.name
        if (meta.phase.equals("PREDICT", true) && meta.remainingToLockMs in 1_600L..2_450L) {
            return "T_MINUS_2S"
        }
        if (meta.phase.equals("RESULTS", true)) return "RESULT"
        if (vis.visualAxisJumpFlag) return "AXIS_JUMP"
        if (vis.doubleWickVisualFlag) return "CHOP"
        if (vis.visualSpikeSpeedPxPerSec >= 35.0) return "SPIKE_${vis.visualSpikeSide.name}"
        if (vis.tapeScrollSpeedNorm >= 1.2) return "FAST_TAPE"
        return if (meta.phase.isNotBlank() && meta.phase != "UNKNOWN") meta.phase else "CONTINUOUS"
    }

    private fun shouldArchiveFrame(
        forced: String?,
        anchor: AnchorState,
        meta: PredikMeta,
        vis: ControlEngineV5.VisualSnapshot,
        timestampMs: Long
    ): Boolean {
        if (!forced.isNullOrBlank()) return true
        // Always capture when roundId or phase flips
        val phaseChanged = meta.phase != lastObservedPhase || meta.roundId != lastObservedRoundId
        if (phaseChanged) return true

        val hotWindow = (meta.phase.equals("PREDICT", true) && meta.remainingToLockMs in 0L..4_500L) ||
            vis.visualSpikeSpeedPxPerSec >= 30.0 ||
            vis.tapeScrollSpeedNorm >= 1.0 ||
            vis.visualAxisJumpFlag ||
            vis.doubleWickVisualFlag

        val interval = if (hotWindow) HOT_WINDOW_INTERVAL_MS else captureIntervalMs
        return anchor.predikDetected || anchor.aggrDetected
            && (timestampMs - lastArchiveQueuedMs) >= interval
    }

    private fun enqueueArchiveTask(
        src: Bitmap,
        predikRectPx: Rect?,
        aggrRectPx: Rect?,
        anchor: AnchorState,
        meta: PredikMeta,
        raw: RawTelemetry,
        visual: ControlEngineV5.VisualSnapshot,
        tag: String,
        timestampMs: Long
    ): Boolean {
        if (archiveQueue.size >= RAM_QUEUE_MAX_TASKS - 2) {
            droppedForOomGuard.incrementAndGet()
            return false
        }

        val predikCrop = predikRectPx?.let { safeCrop(src, it) }
        val aggrCrop = aggrRectPx?.let { safeCrop(src, it) }
        val splitCopy = if (saveSplitFrameToo || (predikCrop == null && aggrCrop == null)) {
            safeScaleCopy(src, 960)
        } else {
            null
        }

        val relToLockMs = if (meta.lockEpochMs > 0L) timestampMs - meta.lockEpochMs else meta.remainingToLockMs
        val roundIdSafe = meta.roundId.ifBlank { "UNSYNCED_${timestampMs / 10_000L}" }
            .replace(Regex("[^a-zA-Z0-9_-]"), "_")

        val metaJson = JSONObject().apply {
            put("type", "FRAME")
            put("roundId", roundIdSafe)
            put("tag", tag)
            put("timestampMs", timestampMs)
            put("relToLockMs", relToLockMs)
            put("phase", meta.phase)
            put("tabSeconds", meta.tabSeconds)
            put("remainingToLockMs", meta.remainingToLockMs)
            put("lockEpochMs", meta.lockEpochMs)
            put("settlePrice", round2(meta.settlePrice))
            put("livePrice", round2(meta.livePrice))
            put("poolInr", round2(meta.poolInr))
            put("upMult", round2(meta.upMultiplier))
            put("downMult", round2(meta.downMultiplier))
            put("recentDots", meta.recentDots)
            put("mausam", meta.mausam)
            put("synced", anchor.bothSynced && meta.synced)
            put("syncStatus", anchor.status.name)
            put("binancePrice", round2(raw.binancePrice))
            put("cvdNow", round2(raw.cvdNow))
            put("cvdDelta1s", round2(raw.cvdDelta1s))
            put("cvdDelta3s", round2(raw.cvdDelta3s))
            put("tapeUsdPerSec", round2(raw.tapeUsdPerSec))
            put("visSpikeSide", visual.visualSpikeSide.name)
            put("visSpikeSpeedPxPerSec", round2(visual.visualSpikeSpeedPxPerSec))
            put("visNormMoveUsdPerSec", round2(visual.visualNormalizedMoveUsdPerSec))
            put("visRetrace", round4(visual.visualRetractionRatio))
            put("visCvdSlope", round4(visual.visualCvdSlope))
            put("tapeScrollNorm", round2(visual.tapeScrollSpeedNorm))
            put("tapeColorBias", round2(visual.tapeColorBias))
            put("tapeGlowDensity", round4(visual.tapeGlowDensity))
            put("doubleWickVisual", visual.doubleWickVisualFlag)
            put("axisJumpVisual", visual.visualAxisJumpFlag)
            put("autoDeleteDisabled", true)
        }

        val task = ArchiveTask(
            roundId = roundIdSafe,
            tag = tag.replace(Regex("[^a-zA-Z0-9_-]"), "_"),
            timestampMs = timestampMs,
            relToLockMs = relToLockMs,
            predikBitmap = predikCrop,
            aggrBitmap = aggrCrop,
            splitBitmap = splitCopy,
            metaJson = metaJson
        )

        synchronized(lock) {
            lastArchiveQueuedMs = timestampMs
            lastObservedPhase = meta.phase
            lastObservedRoundId = meta.roundId
        }

        return try {
            archiveExecutor.execute { writeArchiveTask(task) }
            true
        } catch (_: RejectedExecutionException) {
            droppedForOomGuard.incrementAndGet()
            recycleTaskBitmaps(task)
            false
        }
    }

    private fun writeArchiveTask(task: ArchiveTask) {
        try {
            val dayName = synchronized(dateFmt) { dateFmt.format(Date(task.timestampMs)) }
            val dayDir = File(archiveRoot, dayName)
            val roundDir = File(dayDir, "round_${task.roundId}")
            if (!roundDir.exists()) roundDir.mkdirs()

            var bytesWritten = 0L
            val savedFiles = JSONArray()

            task.predikBitmap?.let { bmp ->
                val f = File(roundDir, "predik_${task.timestampMs}_${task.tag}.jpg")
                bytesWritten += writeBitmapFile(bmp, f, JPEG_QUALITY_CROP)
                savedFiles.put(f.name)
            }
            task.aggrBitmap?.let { bmp ->
                val f = File(roundDir, "aggr_${task.timestampMs}_${task.tag}.jpg")
                bytesWritten += writeBitmapFile(bmp, f, JPEG_QUALITY_CROP)
                savedFiles.put(f.name)
            }
            task.splitBitmap?.let { bmp ->
                val f = File(roundDir, "split_${task.timestampMs}_${task.tag}.jpg")
                bytesWritten += writeBitmapFile(bmp, f, JPEG_QUALITY_SPLIT)
                savedFiles.put(f.name)
            }

            task.metaJson.put("files", savedFiles)
            val manifest = File(roundDir, MANIFEST_NAME)
            val line = (task.metaJson.toString() + "\n").toByteArray(Charsets.UTF_8)
            FileOutputStream(manifest, true).use { fos -> fos.write(line) }
            bytesWritten += line.size

            // Keep round summary refreshed (never wipes existing outcome fields)
            val roundMetaFile = File(roundDir, ROUND_META_NAME)
            val summary = if (roundMetaFile.exists()) {
                try {
                    JSONObject(roundMetaFile.readText())
                } catch (_: Throwable) {
                    JSONObject()
                }
            } else {
                JSONObject()
            }
            summary.put("roundId", task.roundId)
            summary.put("lastTimestampMs", task.timestampMs)
            summary.put("lastTag", task.tag)
            summary.put("mausam", task.metaJson.optString("mausam", "CLEAR"))
            summary.put("poolInr", task.metaJson.optDouble("poolInr", 0.0))
            summary.put("upMult", task.metaJson.optDouble("upMult", 0.0))
            summary.put("downMult", task.metaJson.optDouble("downMult", 0.0))
            summary.put("settlePrice", task.metaJson.optDouble("settlePrice", 0.0))
            summary.put("livePrice", task.metaJson.optDouble("livePrice", 0.0))
            summary.put("lastSpikeSide", task.metaJson.optString("visSpikeSide", "NONE"))
            summary.put("maxSpikeSpeedPx", Math.max(
                summary.optDouble("maxSpikeSpeedPx", 0.0),
                task.metaJson.optDouble("visSpikeSpeedPxPerSec", 0.0)
            ))
            summary.put("maxTapeScrollNorm", Math.max(
                summary.optDouble("maxTapeScrollNorm", 0.0),
                task.metaJson.optDouble("tapeScrollNorm", 0.0)
            ))
            summary.put("frameCount", summary.optInt("frameCount", 0) + 1)
            summary.put("autoDeleteDisabled", true)
            atomicWriteText(roundMetaFile, summary.toString())

            totalSavedFrames.incrementAndGet()
            totalSavedBytes.addAndGet(bytesWritten)
            synchronized(lock) {
                roundDirMap[task.roundId] = roundDir
                if (knownRounds.add(task.roundId)) {
                    totalSavedRounds.set(knownRounds.size.toLong())
                }
                if (totalSavedFrames.get() % 20L == 0L) {
                    saveArchiveIndexLocked()
                }
            }
        } catch (_: Throwable) {
            writeErrors.incrementAndGet()
        } finally {
            recycleTaskBitmaps(task)
        }
    }

    private fun writeBitmapFile(bmp: Bitmap, outFile: File, quality: Int): Long {
        if (bmp.isRecycled) return 0L
        BufferedOutputStream(FileOutputStream(outFile)).use { bos ->
            val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.JPEG
            } else {
                Bitmap.CompressFormat.JPEG
            }
            bmp.compress(fmt, quality.coerceIn(50, 95), bos)
            bos.flush()
        }
        return outFile.length()
    }

    private fun recycleTaskBitmaps(task: ArchiveTask) {
        try {
            if (task.predikBitmap != null && !task.predikBitmap.isRecycled) task.predikBitmap.recycle()
            if (task.aggrBitmap != null && !task.aggrBitmap.isRecycled) task.aggrBitmap.recycle()
            if (task.splitBitmap != null && !task.splitBitmap.isRecycled) task.splitBitmap.recycle()
        } catch (_: Throwable) {
        }
    }

    // -------------------------------------------------------------------------
    // Geometry & Persistence Helpers
    // -------------------------------------------------------------------------

    private fun clampNormRect(r: RectF): RectF {
        val left = r.left.coerceIn(0f, 0.96f)
        val top = r.top.coerceIn(0f, 0.96f)
        val right = r.right.coerceIn(left + 0.04f, 1f)
        val bottom = r.bottom.coerceIn(top + 0.04f, 1f)
        return RectF(left, top, right, bottom)
    }

    private fun denormalizeRect(norm: RectF, w: Int, h: Int): Rect {
        val left = (norm.left * w).toInt().coerceIn(0, w - 2)
        val top = (norm.top * h).toInt().coerceIn(0, h - 2)
        val right = (norm.right * w).toInt().coerceIn(left + 1, w)
        val bottom = (norm.bottom * h).toInt().coerceIn(top + 1, h)
        return Rect(left, top, right, bottom)
    }

    private fun safeCrop(src: Bitmap, rect: Rect): Bitmap? {
        return try {
            val x = rect.left.coerceIn(0, src.width - 1)
            val y = rect.top.coerceIn(0, src.height - 1)
            val cw = rect.width().coerceIn(1, src.width - x)
            val ch = rect.height().coerceIn(1, src.height - y)
            Bitmap.createBitmap(src, x, y, cw, ch)
        } catch (_: Throwable) {
            null
        }
    }

    private fun safeScaleCopy(src: Bitmap, maxWidth: Int): Bitmap? {
        return try {
            if (src.width <= maxWidth) {
                src.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                val scale = maxWidth.toFloat() / src.width.toFloat()
                val nw = Math.max(64, maxWidth)
                val nh = Math.max(64, Math.round(src.height * scale))
                Bitmap.createScaledBitmap(src, nw, nh, true)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun findRoundDirOnDisk(roundId: String): File? {
        val safe = roundId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val days = archiveRoot.listFiles { f -> f.isDirectory } ?: return null
        for (day in days.sortedByDescending { it.name }) {
            val candidate = File(day, "round_$safe")
            if (candidate.exists() && candidate.isDirectory) return candidate
        }
        return null
    }

    private fun loadArchiveIndexLocked() {
        val f = File(archiveRoot, INDEX_FILE_NAME)
        if (!f.exists() || !f.canRead()) return
        try {
            val obj = JSONObject(f.readText())
            totalSavedFrames.set(obj.optLong("savedFrames", 0L))
            totalSavedBytes.set(obj.optLong("savedBytes", 0L))
            totalSavedRounds.set(obj.optLong("savedRounds", 0L))
        } catch (_: Throwable) {
        }
    }

    private fun saveArchiveIndexLocked() {
        try {
            val obj = JSONObject().apply {
                put("savedFrames", totalSavedFrames.get())
                put("savedBytes", totalSavedBytes.get())
                put("savedRounds", totalSavedRounds.get())
                put("autoDeleteEnabled", false)
                put("edge80Achieved", edge80Achieved)
                put("updatedAtMs", System.currentTimeMillis())
            }
            atomicWriteText(File(archiveRoot, INDEX_FILE_NAME), obj.toString())
        } catch (_: Throwable) {
        }
    }

    private fun atomicWriteText(target: File, text: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun resolveArchiveRoot(ctx: Context): File {
        return try {
            ctx.getExternalFilesDir(null)?.let { File(it, ARCHIVE_DIR_NAME) }
                ?: File(ctx.filesDir, ARCHIVE_DIR_NAME)
        } catch (_: Throwable) {
            File(ctx.filesDir, ARCHIVE_DIR_NAME)
        }
    }
}
