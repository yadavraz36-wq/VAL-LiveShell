package com.`val`.liveshell

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

// ==================== 1. NOTIFICATION BRAIN (READ + DIRECT REPLY) ====================
class VALNotificationService : NotificationListenerService() {

    companion object {
        @Volatile
        var instance: VALNotificationService? = null

        @Volatile
        var onNotificationEvent: ((String, String) -> Unit)? = null

        private val recentLock = Any()
        private val recentList = mutableListOf<JSONObject>()
        private val replyActions = ConcurrentHashMap<String, Pair<Notification.Action, RemoteInput>>()

        fun getRecentJson(): String {
            val arr = JSONArray()
            synchronized(recentLock) {
                recentList.forEach { arr.put(it) }
            }
            return arr.toString()
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName == packageName) return
        val notif = sbn.notification ?: return
        val extras = notif.extras ?: Bundle()
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        if (title.isEmpty() && text.isEmpty()) return

        var canReply = false
        notif.actions?.forEach { action ->
            val ri = action.remoteInputs?.firstOrNull()
            if (ri != null && action.actionIntent != null) {
                replyActions[sbn.key] = Pair(action, ri)
                canReply = true
            }
        }

        val obj = JSONObject().apply {
            put("key", sbn.key)
            put("pkg", sbn.packageName)
            put("title", title)
            put("text", text)
            put("time", sbn.postTime)
            put("canReply", canReply)
        }

        synchronized(recentLock) {
            recentList.add(0, obj)
            if (recentList.size > 50) recentList.removeAt(recentList.lastIndex)
        }
        onNotificationEvent?.invoke("val:notif", obj.toString())
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn?.key?.let { replyActions.remove(it) }
    }

    fun replyTo(key: String, replyText: String): Boolean {
        val pair = replyActions[key] ?: return false
        return try {
            val (action, remoteInput) = pair
            val intent = Intent()
            val bundle = Bundle().apply {
                putCharSequence(remoteInput.resultKey, replyText)
            }
            RemoteInput.addResultsToIntent(arrayOf(remoteInput), intent, bundle)
            action.actionIntent.send(this, 0, intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun dismiss(key: String): Boolean {
        return try {
            cancelNotification(key)
            replyActions.remove(key)
            true
        } catch (e: Exception) {
            false
        }
    }
}

// ==================== 2. BOOT AUTO-START RECEIVER ====================
class VALBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            runCatching {
                val svc = Intent(context, VALCoreService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svc)
                } else {
                    context.startService(svc)
                }
            }
        }
    }
}

// ==================== 3. EXACT ALARM SCHEDULER & RECEIVER ====================
class VALAlarmReceiver : BroadcastReceiver() {
    companion object {
        @Volatile
        var onAlarmFired: ((String) -> Unit)? = null
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val id = intent?.getStringExtra("alarm_id") ?: "default"
        val payload = intent?.getStringExtra("alarm_payload") ?: ""
        val json = JSONObject().apply {
            put("id", id)
            put("payload", payload)
            put("time", System.currentTimeMillis())
        }.toString()
        onAlarmFired?.invoke(json)
    }
}

class VALAlarmScheduler(private val context: Context) {
    fun scheduleExact(id: String, triggerAtMillis: Long, payload: String): String {
        return try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, VALAlarmReceiver::class.java).apply {
                putExtra("alarm_id", id)
                putExtra("alarm_payload", payload)
            }
            val pi = PendingIntent.getBroadcast(
                context,
                id.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
                "OK_INEXACT"
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
                "OK"
            }
        } catch (e: Exception) {
            "ERROR: ${e.message}"
        }
    }

    fun cancel(id: String): Boolean {
        return try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, VALAlarmReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                context,
                id.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.cancel(pi)
            true
        } catch (e: Exception) {
            false
        }
    }
}

// ==================== 4. SYSTEM-WIDE FLOATING OVERLAY (OVER ALL APPS) ====================
class VALOverlayManager(
    private val context: Context,
    private val onEvent: (String, String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    @Volatile
    private var overlayView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var lastTapMs = 0L

    fun isShowing(): Boolean = overlayView != null

    fun show(text: String, x: Int, y: Int, bgHex: String, textHex: String): String {
        if (!Settings.canDrawOverlays(context)) {
            return "ERROR: Overlay permission required"
        }
        mainHandler.post {
            runCatching {
                val existing = overlayView
                if (existing != null) {
                    existing.text = text
                    return@post
                }

                val bgColor = runCatching { Color.parseColor(bgHex.ifBlank { "#E6081224" }) }
                    .getOrDefault(Color.parseColor("#E6081224"))
                val txtColor = runCatching { Color.parseColor(textHex.ifBlank { "#00E5FF" }) }
                    .getOrDefault(Color.parseColor("#00E5FF"))

                val tv = TextView(context).apply {
                    this.text = text.ifBlank { "VAL" }
                    setTextColor(txtColor)
                    textSize = 13f
                    typeface = Typeface.MONOSPACE
                    setPadding(28, 16, 28, 16)
                    background = GradientDrawable().apply {
                        setColor(bgColor)
                        setStroke(2, Color.parseColor("#00E5FF"))
                        cornerRadius = 40f
                    }
                }

                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    this.x = x.coerceAtLeast(0)
                    this.y = y.coerceAtLeast(0)
                }

                var startX = 0
                var startY = 0
                var touchX = 0f
                var touchY = 0f

                tv.setOnTouchListener { v, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            startX = lp.x
                            startY = lp.y
                            touchX = event.rawX
                            touchY = event.rawY
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            lp.x = startX + (event.rawX - touchX).toInt()
                            lp.y = startY + (event.rawY - touchY).toInt()
                            runCatching { wm.updateViewLayout(v, lp) }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            val dx = abs(event.rawX - touchX)
                            val dy = abs(event.rawY - touchY)
                            if (dx < 15 && dy < 15) {
                                val now = System.currentTimeMillis()
                                if (now - lastTapMs < 350L) {
                                    // Double tap: bring VAL OS to front
                                    val launch = Intent(context, MainActivity::class.java).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                                    }
                                    runCatching { context.startActivity(launch) }
                                } else {
                                    onEvent("val:overlay_tap", JSONObject().put("x", lp.x).put("y", lp.y).toString())
                                }
                                lastTapMs = now
                            }
                            true
                        }
                        else -> false
                    }
                }

                wm.addView(tv, lp)
                overlayView = tv
                layoutParams = lp
            }
        }
        return "OK"
    }

    fun updateText(text: String): Boolean {
        val v = overlayView ?: return false
        mainHandler.post { runCatching { v.text = text } }
        return true
    }

    fun hide(): Boolean {
        val v = overlayView ?: return false
        overlayView = null
        layoutParams = null
        mainHandler.post { runCatching { wm.removeView(v) } }
        return true
    }
}

// ==================== 5. HARDWARE SENSORS & TORCH ENGINE ====================
class VALSensorEngine(
    private val context: Context,
    private val onEvent: (String, String) -> Unit
) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val lastEmit = ConcurrentHashMap<Int, Long>()
    private val minIntervalMs = ConcurrentHashMap<Int, Long>()

    fun startSensor(typeName: String, intervalMs: Int = 250): Boolean {
        val type = when (typeName.lowercase()) {
            "accel", "accelerometer" -> Sensor.TYPE_ACCELEROMETER
            "gyro", "gyroscope" -> Sensor.TYPE_GYROSCOPE
            "light" -> Sensor.TYPE_LIGHT
            "magnet", "magnetic" -> Sensor.TYPE_MAGNETIC_FIELD
            "proximity" -> Sensor.TYPE_PROXIMITY
            else -> return false
        }
        val sensor = sm.getDefaultSensor(type) ?: return false
        minIntervalMs[type] = intervalMs.coerceIn(50, 5000).toLong()
        return sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    fun stopAll() {
        runCatching { sm.unregisterListener(this) }
        lastEmit.clear()
        minIntervalMs.clear()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        val type = event.sensor.type
        val now = System.currentTimeMillis()
        val gap = minIntervalMs[type] ?: 250L
        val prev = lastEmit[type] ?: 0L
        if (now - prev < gap) return
        lastEmit[type] = now

        val name = when (type) {
            Sensor.TYPE_ACCELEROMETER -> "accel"
            Sensor.TYPE_GYROSCOPE -> "gyro"
            Sensor.TYPE_LIGHT -> "light"
            Sensor.TYPE_MAGNETIC_FIELD -> "magnetic"
            Sensor.TYPE_PROXIMITY -> "proximity"
            else -> "sensor_$type"
        }
        val vals = JSONArray()
        event.values.forEach { vals.put(it.toDouble()) }
        onEvent("val:sensor", JSONObject().put("type", name).put("values", vals).toString())
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    fun setTorch(enabled: Boolean): Boolean {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            cm.setTorchMode(camId, enabled)
            true
        } catch (e: Exception) {
            false
        }
    }
}
