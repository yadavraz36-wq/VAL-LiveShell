package com.`val`.liveshell

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor

/**
 * VAL OS v5.0 — Active Keep-Awake Manager
 *
 * - Linked directly to dynamic Predik + aggr.trade auto-detection.
 * - Uses a 1x1 transparent TYPE_APPLICATION_OVERLAY view (FLAG_KEEP_SCREEN_ON)
 *   so floating/split apps stay awake even when MainActivity is not focused.
 * - Mirrors FLAG_KEEP_SCREEN_ON on attached MainActivity as backup.
 * - Applies optional gentle brightness dim ONLY via window brightness override
 *   (no global system brightness mutation; auto-resets immediately on release).
 * - Reports low-battery & thermal/heat warnings for HUD display without silently
 *   killing an active session.
 */
class ScreenKeepAwakeManager(context: Context) {

    data class KeepAwakeState(
        val active: Boolean,
        val autoDetected: Boolean,
        val manualOverride: Boolean,
        val manualPaused: Boolean,
        val killSwitch: Boolean,
        val overlayAttached: Boolean,
        val hasOverlayPermission: Boolean,
        val gentleDimEnabled: Boolean,
        val dimLevel: Float,
        val batteryPct: Int,
        val isCharging: Boolean,
        val batteryTempC: Float,
        val thermalStatus: Int,
        val thermalLabel: String,
        val warnings: List<String>,
        val reason: String,
        val updatedAtMs: Long
    ) {
        fun toJson(): JSONObject {
            val arr = JSONArray()
            for (w in warnings) arr.put(w)
            val tempRounded = if (batteryTempC.isFinite()) {
                Math.round(batteryTempC * 10.0) / 10.0
            } else {
                0.0
            }
            return JSONObject().apply {
                put("active", active)
                put("autoDetected", autoDetected)
                put("manualOverride", manualOverride)
                put("manualPaused", manualPaused)
                put("killSwitch", killSwitch)
                put("overlayAttached", overlayAttached)
                put("hasOverlayPermission", hasOverlayPermission)
                put("gentleDimEnabled", gentleDimEnabled)
                put("dimLevel", Math.round(dimLevel * 100.0) / 100.0)
                put("batteryPct", batteryPct)
                put("isCharging", isCharging)
                put("batteryTempC", tempRounded)
                put("thermalStatus", thermalStatus)
                put("thermalLabel", thermalLabel)
                put("warnings", arr)
                put("reason", reason)
                put("updatedAtMs", updatedAtMs)
            }
        }
    }

    companion object {
        const val DEFAULT_DIM_BRIGHTNESS = 0.22f
        const val MIN_DIM_BRIGHTNESS = 0.08f
        const val MAX_DIM_BRIGHTNESS = 0.65f
        const val DEFAULT_LOW_BATTERY_WARN_PCT = 20
        const val DEFAULT_CRIT_BATTERY_WARN_PCT = 15
        const val DEFAULT_HEAT_WARN_TEMP_C = 41.0f
        const val DEFAULT_HEAT_CRIT_TEMP_C = 44.0f

        private const val WAKELOCK_TAG = "VAL:KeepAwakePartial"
        private const val WAKELOCK_TIMEOUT_MS = 60L * 60L * 1000L // 1 hour safety cap
        private const val WAKELOCK_REFRESH_MS = 45L * 60L * 1000L // refresh before expiry
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<(KeepAwakeState) -> Unit>()

    private var started = false
    private var released = false

    private var activityRef: WeakReference<Activity>? = null
    private var overlayView: View? = null
    private var overlayAttached = false
    private var partialWakeLock: PowerManager.WakeLock? = null
    private var lastWakeLockAcquireMs = 0L

    // Control flags
    @Volatile private var autoDetected = false
    @Volatile private var manualOverride = false
    @Volatile private var manualPaused = false
    @Volatile private var killSwitch = false
    @Volatile private var gentleDimEnabled = false
    @Volatile private var dimLevel = DEFAULT_DIM_BRIGHTNESS

    // Thresholds (warnings only — never silently kill active session)
    @Volatile private var lowBatteryWarnPct = DEFAULT_LOW_BATTERY_WARN_PCT
    @Volatile private var critBatteryWarnPct = DEFAULT_CRIT_BATTERY_WARN_PCT
    @Volatile private var heatWarnTempC = DEFAULT_HEAT_WARN_TEMP_C
    @Volatile private var heatCritTempC = DEFAULT_HEAT_CRIT_TEMP_C

    // Device telemetry
    @Volatile private var batteryPct = -1
    @Volatile private var isCharging = false
    @Volatile private var batteryTempC = Float.NaN
    @Volatile private var thermalStatus = PowerManager.THERMAL_STATUS_NONE
    @Volatile private var lastReason = "INIT"

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            if (updateBatteryFromIntent(intent)) {
                syncAndBroadcast()
            }
        }
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        val changed: Boolean
        synchronized(lock) {
            changed = thermalStatus != status
            thermalStatus = status
        }
        if (changed) {
            syncAndBroadcast()
        }
    }

    private val mainExecutor = Executor { command ->
        mainHandler.post(command)
    }

    private val keepAliveRefreshRunnable = object : Runnable {
        override fun run() {
            val shouldContinue: Boolean
            synchronized(lock) {
                shouldContinue = started && !released && shouldStayAwakeLocked()
                if (shouldContinue) {
                    refreshWakeLockLocked(System.currentTimeMillis())
                }
            }
            if (shouldContinue) {
                mainHandler.postDelayed(this, WAKELOCK_REFRESH_MS)
            }
        }
    }

    fun start() {
        val shouldInit: Boolean
        synchronized(lock) {
            if (started || released) return
            started = true
            shouldInit = true
        }
        if (!shouldInit) return

        // Read initial sticky battery state
        try {
            val sticky = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) {
                updateBatteryFromIntent(sticky)
            }
        } catch (_: Throwable) {
            // Safe fallback
        }

        // Register battery updates
        try {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appContext.registerReceiver(batteryReceiver, filter)
            }
        } catch (_: Throwable) {
            // Safe fallback
        }

        // Register thermal listener (API 29+)
        try {
            synchronized(lock) {
                thermalStatus = powerManager.currentThermalStatus
            }
            powerManager.addThermalStatusListener(mainExecutor, thermalListener)
        } catch (_: Throwable) {
            // Some OEM builds restrict listener registration
        }

        syncAndBroadcast()
    }

    fun addListener(listener: (KeepAwakeState) -> Unit) {
        listeners.add(listener)
        listener(getState())
    }

    fun removeListener(listener: (KeepAwakeState) -> Unit) {
        listeners.remove(listener)
    }

    fun attachActivity(activity: Activity) {
        synchronized(lock) {
            activityRef = WeakReference(activity)
        }
        mainHandler.post { applyWindowFlagsOnMain() }
    }

    fun detachActivity(activity: Activity) {
        val wasSame: Boolean
        synchronized(lock) {
            val current = activityRef?.get()
            wasSame = (current == null || current === activity)
            if (wasSame) {
                activityRef = null
            }
        }
        if (wasSame) {
            mainHandler.post {
                try {
                    activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val attrs = activity.window.attributes
                    if (attrs.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
                        attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                        activity.window.attributes = attrs
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    /**
     * Driven directly by Predik + aggr.trade auto-detection.
     * true  -> activates keep-awake (unless paused or kill-switched).
     * false -> releases keep-awake to normal timeout (unless manualOverride is ON).
     */
    fun setAutoDetected(detected: Boolean) {
        synchronized(lock) {
            if (autoDetected == detected) return
            autoDetected = detected
            lastReason = if (detected) "AUTO_DETECT_ON" else "AUTO_DETECT_STANDBY"
        }
        syncAndBroadcast()
    }

    fun setManualOverride(enabled: Boolean) {
        synchronized(lock) {
            if (manualOverride == enabled) return
            manualOverride = enabled
            lastReason = if (enabled) "MANUAL_OVERRIDE_ON" else "MANUAL_OVERRIDE_OFF"
        }
        syncAndBroadcast()
    }

    fun setManualPaused(paused: Boolean) {
        synchronized(lock) {
            if (manualPaused == paused) return
            manualPaused = paused
            lastReason = if (paused) "MANUAL_PAUSE" else "MANUAL_RESUME"
        }
        syncAndBroadcast()
    }

    fun triggerKillSwitch() {
        synchronized(lock) {
            killSwitch = true
            manualOverride = false
            lastReason = "KILL_SWITCH"
        }
        syncAndBroadcast()
    }

    fun clearKillSwitch() {
        synchronized(lock) {
            if (!killSwitch) return
            killSwitch = false
            lastReason = "KILL_SWITCH_CLEARED"
        }
        syncAndBroadcast()
    }

    fun setGentleDim(enabled: Boolean, level: Float = dimLevel) {
        val clamped = level.coerceIn(MIN_DIM_BRIGHTNESS, MAX_DIM_BRIGHTNESS)
        synchronized(lock) {
            if (gentleDimEnabled == enabled && dimLevel == clamped) return
            gentleDimEnabled = enabled
            dimLevel = clamped
            lastReason = if (enabled) "GENTLE_DIM_ON" else "GENTLE_DIM_OFF"
        }
        syncAndBroadcast()
    }

    fun setWarningThresholds(
        lowBatteryPct: Int = lowBatteryWarnPct,
        critBatteryPct: Int = critBatteryWarnPct,
        heatWarnC: Float = heatWarnTempC,
        heatCritC: Float = heatCritTempC
    ) {
        synchronized(lock) {
            lowBatteryWarnPct = lowBatteryPct.coerceIn(5, 50)
            critBatteryWarnPct = critBatteryPct.coerceIn(2, lowBatteryWarnPct)
            heatWarnTempC = heatWarnC.coerceIn(35.0f, 50.0f)
            heatCritTempC = heatCritC.coerceIn(heatWarnTempC, 55.0f)
        }
        syncAndBroadcast()
    }

    fun isActive(): Boolean {
        synchronized(lock) {
            return !released && shouldStayAwakeLocked()
        }
    }

    fun getState(): KeepAwakeState {
        synchronized(lock) {
            return buildStateLocked()
        }
    }

    fun getStatusJson(): String {
        return getState().toJson().toString()
    }

    fun release() {
        val wasStarted: Boolean
        synchronized(lock) {
            if (released) return
            released = true
            wasStarted = started
            started = false
            autoDetected = false
            manualOverride = false
            lastReason = "RELEASED"
            releaseWakeLockLocked()
        }

        mainHandler.removeCallbacks(keepAliveRefreshRunnable)

        if (wasStarted) {
            try {
                appContext.unregisterReceiver(batteryReceiver)
            } catch (_: Throwable) {
            }
            try {
                powerManager.removeThermalStatusListener(thermalListener)
            } catch (_: Throwable) {
            }
        }

        val finalState = getState()
        mainHandler.post {
            detachOverlayOnMain()
            clearActivityFlagsOnMain()
        }
        dispatchState(finalState)
        listeners.clear()
    }

    private fun shouldStayAwakeLocked(): Boolean {
        return !killSwitch && !manualPaused && (autoDetected || manualOverride)
    }

    private fun updateBatteryFromIntent(intent: Intent): Boolean {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val tempRaw = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)

        val newPct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val newCharging = (status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL)
        val newTemp = if (tempRaw > 0) tempRaw / 10.0f else Float.NaN

        synchronized(lock) {
            val tempChanged = when {
                batteryTempC.isNaN() && newTemp.isNaN() -> false
                batteryTempC.isNaN() || newTemp.isNaN() -> true
                else -> Math.abs(batteryTempC - newTemp) >= 0.5f
            }
            val changed = (newPct != batteryPct) || (newCharging != isCharging) || tempChanged
            if (newPct >= 0) batteryPct = newPct
            isCharging = newCharging
            if (!newTemp.isNaN()) batteryTempC = newTemp
            return changed
        }
    }

    private fun syncAndBroadcast() {
        val stateSnapshot: KeepAwakeState
        val activeNow: Boolean
        synchronized(lock) {
            if (released) return
            activeNow = shouldStayAwakeLocked()
            if (activeNow) {
                refreshWakeLockLocked(System.currentTimeMillis())
                mainHandler.removeCallbacks(keepAliveRefreshRunnable)
                mainHandler.postDelayed(keepAliveRefreshRunnable, WAKELOCK_REFRESH_MS)
            } else {
                releaseWakeLockLocked()
                mainHandler.removeCallbacks(keepAliveRefreshRunnable)
            }
            stateSnapshot = buildStateLocked()
        }

        mainHandler.post {
            applyWindowFlagsOnMain()
            // Re-read overlay attachment status after main-thread apply
            val postApply = getState()
            dispatchState(postApply)
        }

        if (!activeNow && stateSnapshot.warnings.isNotEmpty()) {
            dispatchState(stateSnapshot)
        }
    }

    private fun refreshWakeLockLocked(nowMs: Long) {
        try {
            val wl = partialWakeLock ?: powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                WAKELOCK_TAG
            ).apply {
                setReferenceCounted(false)
                partialWakeLock = this
            }
            if (!wl.isHeld || (nowMs - lastWakeLockAcquireMs) >= WAKELOCK_REFRESH_MS) {
                wl.acquire(WAKELOCK_TIMEOUT_MS)
                lastWakeLockAcquireMs = nowMs
            }
        } catch (_: Throwable) {
            // Safe fallback
        }
    }

    private fun releaseWakeLockLocked() {
        try {
            val wl = partialWakeLock
            if (wl != null && wl.isHeld) {
                wl.release()
            }
        } catch (_: Throwable) {
        } finally {
            lastWakeLockAcquireMs = 0L
        }
    }

    private fun applyWindowFlagsOnMain() {
        val active: Boolean
        val dimOn: Boolean
        val targetBrightness: Float
        val activity: Activity?

        synchronized(lock) {
            active = !released && shouldStayAwakeLocked()
            dimOn = active && gentleDimEnabled
            targetBrightness = if (dimOn) dimLevel else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            activity = activityRef?.get()
        }

        // 1. Update Activity window backup flag
        if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            try {
                if (active) {
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                val attrs = activity.window.attributes
                if (attrs.screenBrightness != targetBrightness) {
                    attrs.screenBrightness = targetBrightness
                    activity.window.attributes = attrs
                }
            } catch (_: Throwable) {
            }
        }

        // 2. Update 1x1 transparent overlay (keeps screen awake over Predik + aggr.trade)
        if (!active) {
            detachOverlayOnMain()
            return
        }

        if (!Settings.canDrawOverlays(appContext)) {
            detachOverlayOnMain()
            return
        }

        val params = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            alpha = 1.0f // Transparent pixels, alpha=1 so OEM WMS honors flags
            screenBrightness = targetBrightness
        }

        val existing = overlayView
        if (existing != null && overlayAttached) {
            try {
                windowManager.updateViewLayout(existing, params)
                return
            } catch (_: Throwable) {
                detachOverlayOnMain()
            }
        }

        try {
            val view = View(appContext).apply {
                setBackgroundColor(Color.TRANSPARENT)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            windowManager.addView(view, params)
            synchronized(lock) {
                overlayView = view
                overlayAttached = true
            }
        } catch (_: Throwable) {
            synchronized(lock) {
                overlayView = null
                overlayAttached = false
            }
        }
    }

    private fun detachOverlayOnMain() {
        val view: View?
        synchronized(lock) {
            view = overlayView
            overlayView = null
            overlayAttached = false
        }
        if (view != null) {
            try {
                windowManager.removeViewImmediate(view)
            } catch (_: Throwable) {
                try {
                    windowManager.removeView(view)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun clearActivityFlagsOnMain() {
        val activity = synchronized(lock) { activityRef?.get() } ?: return
        try {
            if (!activity.isFinishing && !activity.isDestroyed) {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val attrs = activity.window.attributes
                attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                activity.window.attributes = attrs
            }
        } catch (_: Throwable) {
        }
    }

    private fun buildStateLocked(): KeepAwakeState {
        val warnings = ArrayList<String>(2)
        if (!isCharging && batteryPct in 0..critBatteryWarnPct) {
            warnings.add("BATTERY_CRITICAL:${batteryPct}%")
        } else if (!isCharging && batteryPct in 0..lowBatteryWarnPct) {
            warnings.add("BATTERY_LOW:${batteryPct}%")
        }

        if ((batteryTempC.isFinite() && batteryTempC >= heatCritTempC) ||
            thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL
        ) {
            warnings.add("HEAT_CRITICAL")
        } else if ((batteryTempC.isFinite() && batteryTempC >= heatWarnTempC) ||
            thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        ) {
            warnings.add("HEAT_WARN")
        }

        val hasOverlayPerm = try {
            Settings.canDrawOverlays(appContext)
        } catch (_: Throwable) {
            false
        }

        if (shouldStayAwakeLocked() && !hasOverlayPerm) {
            warnings.add("OVERLAY_PERM_MISSING")
        }

        return KeepAwakeState(
            active = !released && shouldStayAwakeLocked(),
            autoDetected = autoDetected,
            manualOverride = manualOverride,
            manualPaused = manualPaused,
            killSwitch = killSwitch,
            overlayAttached = overlayAttached,
            hasOverlayPermission = hasOverlayPerm,
            gentleDimEnabled = gentleDimEnabled,
            dimLevel = dimLevel,
            batteryPct = batteryPct,
            isCharging = isCharging,
            batteryTempC = batteryTempC,
            thermalStatus = thermalStatus,
            thermalLabel = thermalLabel(thermalStatus),
            warnings = warnings,
            reason = lastReason,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    private fun thermalLabel(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "UNKNOWN"
    }

    private fun dispatchState(state: KeepAwakeState) {
        for (l in listeners) {
            try {
                l(state)
            } catch (_: Throwable) {
            }
        }
    }
}
