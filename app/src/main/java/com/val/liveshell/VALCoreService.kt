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
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.URLDecoder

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
                else "Mesh :8001 + Static Server Active"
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

    private fun getVaultRoot(): File {
        val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "VAL_OS")
        } else {
            filesDir
        }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun startMeshServer() {
        runCatching {
            meshServer = MeshHttpServer(8001) { getVaultRoot() }.apply { start() }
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

    private class MeshHttpServer(
        port: Int,
        private val rootProvider: () -> File
    ) : NanoHTTPD(port) {

        private fun withCors(resp: Response): Response {
            resp.addHeader("Access-Control-Allow-Origin", "*")
            resp.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            resp.addHeader("Access-Control-Allow-Headers", "*")
            return resp
        }

        private fun guessMime(name: String): String {
            return when (name.substringAfterLast('.', "").lowercase()) {
                "html", "htm" -> "text/html; charset=utf-8"
                "js", "mjs" -> "application/javascript; charset=utf-8"
                "css" -> "text/css; charset=utf-8"
                "json", "jsonl" -> "application/json; charset=utf-8"
                "svg" -> "image/svg+xml"
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "webp" -> "image/webp"
                "mp4" -> "video/mp4"
                "wav" -> "audio/wav"
                "mp3" -> "audio/mpeg"
                "wasm" -> "application/wasm"
                "glb" -> "model/gltf-binary"
                "gltf" -> "model/gltf+json"
                "txt", "md", "csv" -> "text/plain; charset=utf-8"
                else -> "application/octet-stream"
            }
        }

        override fun serve(session: IHTTPSession): Response {
            if (session.method == Method.OPTIONS) {
                return withCors(newFixedLengthResponse(Response.Status.OK, "text/plain", ""))
            }
            val uri = session.uri ?: "/"
            return when {
                uri == "/ping" || uri == "/status" -> {
                    val json = JSONObject().apply {
                        put("status", "ok")
                        put("node", "VAL-OS-Pad2")
                        put("accessibility", VALAccessibilityService.instance != null)
                        put("notifications", VALNotificationService.instance != null)
                    }
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json", json.toString()))
                }
                uri == "/freeze" -> {
                    onFreezeCallback?.invoke()
                    withCors(newFixedLengthResponse(Response.Status.OK, "application/json", """{"status":"frozen"}"""))
                }
                uri.startsWith("/files/") -> {
                    val rel = URLDecoder.decode(uri.removePrefix("/files/"), "UTF-8")
                    val root = rootProvider().canonicalFile
                    val target = File(root, rel).canonicalFile
                    if (!target.path.startsWith(root.path) || !target.exists() || !target.isFile) {
                        withCors(newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found"))
                    } else {
                        withCors(newChunkedResponse(Response.Status.OK, guessMime(target.name), FileInputStream(target)))
                    }
                }
                else -> withCors(newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "VAL Mesh :8001"))
            }
        }
    }
}
