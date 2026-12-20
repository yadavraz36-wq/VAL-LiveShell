package com.`val`.liveshell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject

class VALCoreService : Service() {

    companion object {
        const val ACTION_SAFE_FREEZE = "com.val.liveshell.ACTION_SAFE_FREEZE"
        const val ACTION_ENABLE_PROJECTION = "com.val.liveshell.ACTION_ENABLE_PROJECTION"
        const val CHANNEL_ID = "val_os_core_channel"
        @Volatile
        var isRunning: Boolean = false
        @Volatile
        var onFreezeCallback: (() -> Unit)? = null
        @Volatile
        var onProjectionReady: (() -> Unit)? = null
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var meshServer: MeshHttpServer? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createChannel()
        startForegroundSafe(enableProjection = false)
        acquireLocks()
        startMeshServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SAFE_FREEZE -> {
                onFreezeCallback?.invoke()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ENABLE_PROJECTION -> {
                startForegroundSafe(enableProjection = true)
                onProjectionReady?.invoke()
                onProjectionReady = null
            }
        }
        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "VAL OS Core Engine",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun startForegroundSafe(enableProjection: Boolean) {
        val freezeIntent = Intent(this, VALCoreService::class.java).apply {
            action = ACTION_SAFE_FREEZE
        }
        val freezePending = PendingIntent.getService(
            this, 1, freezeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("VAL OS Microkernel v3")
            .setContentText(
                if (enableProjection) "Mesh :8001 + Screen Vision Active"
                else "Mesh :8001 active | Idle RAM minimal"
            )
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .addAction(
                Notification.Action.Builder(null, "SAFE_FREEZE", freezePending).build()
            )
            .setOngoing(true)
            .build()

        runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                    val fgsType = if (enableProjection) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    }
                    startForeground(101, notif, fgsType)
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && enableProjection -> {
                    startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                }
                else -> startForeground(101, notif)
            }
        }.onFailure {
            runCatching { startForeground(101, notif) }
        }
    }

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VALOS::CoreWakeLock").apply {
                acquire()
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "VALOS::WifiLock").apply {
                acquire()
            }
        }
    }

    private fun startMeshServer() {
        runCatching {
            meshServer = MeshHttpServer(8001).apply { start() }
        }
    }

    override fun onDestroy() {
        isRunning = false
        runCatching { meshServer?.stop() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private class MeshHttpServer(port: Int) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri ?: "/"
            return when (uri) {
                "/ping", "/status" -> {
                    val json = JSONObject().apply {
                        put("status", "ok")
                        put("node", "VAL-OS-Pad2")
                        put("accessibility", VALAccessibilityService.instance != null)
                    }
                    newFixedLengthResponse(Response.Status.OK, "application/json", json.toString())
                }
                "/freeze" -> {
                    onFreezeCallback?.invoke()
                    newFixedLengthResponse(Response.Status.OK, "application/json", """{"status":"frozen"}""")
                }
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "VAL Mesh :8001")
            }
        }
    }
}
