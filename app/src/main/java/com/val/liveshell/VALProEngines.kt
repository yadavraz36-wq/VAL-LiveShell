package com.`val`.liveshell

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// ==================== 1. NATIVE WEBSOCKET ENGINE (1-SEC MARKET STREAMS) ====================
class VALWebSocketManager(private val onEvent: (String, String) -> Unit) {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val sockets = ConcurrentHashMap<String, WebSocket>()

    fun connect(id: String, url: String): Boolean {
        close(id)
        return try {
            val req = Request.Builder().url(url).build()
            val ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    onEvent("val:ws_open", JSONObject().put("id", id).toString())
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    onEvent("val:ws_msg", JSONObject().put("id", id).put("data", text).toString())
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    sockets.remove(id)
                    onEvent("val:ws_err", JSONObject().put("id", id).put("error", t.message ?: "fail").toString())
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    sockets.remove(id)
                    onEvent("val:ws_close", JSONObject().put("id", id).put("code", code).toString())
                }
            })
            sockets[id] = ws
            true
        } catch (e: Exception) {
            false
        }
    }

    fun send(id: String, msg: String): Boolean = sockets[id]?.send(msg) ?: false

    fun close(id: String): Boolean {
        return sockets.remove(id)?.close(1000, "closed") ?: false
    }

    fun closeAll() {
        sockets.values.forEach { runCatching { it.close(1000, "shutdown") } }
        sockets.clear()
    }
}

// ==================== 2. PRO VOICE (RMS SPEECH + 48KHZ WAV RECORDER) ====================
class VALVoiceEngine(
    private val context: Context,
    private val onEvent: (String, String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private val isRecordingWav = AtomicBoolean(false)
    private var wavThread: Thread? = null
    private var currentWavPath: String = ""

    fun startListening(lang: String = "hi-IN") {
        mainHandler.post {
            runCatching {
                stopListeningInternal()
                if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                    onEvent("val:voice_err", """{"error":"SpeechRecognizer unavailable"}""")
                    return@runCatching
                }
                val sr = SpeechRecognizer.createSpeechRecognizer(context)
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        onEvent("val:voice_state", """{"state":"listening"}""")
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {
                        val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        onEvent("val:voice_rms", """{"rms":$norm}""")
                    }
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        onEvent("val:voice_state", """{"state":"processing"}""")
                    }
                    override fun onError(error: Int) {
                        onEvent("val:voice_err", """{"code":$error}""")
                    }
                    override fun onResults(results: Bundle?) {
                        val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = list?.firstOrNull() ?: ""
                        onEvent("val:voice_result", JSONObject().put("text", text).put("final", true).toString())
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = list?.firstOrNull() ?: ""
                        if (text.isNotEmpty()) {
                            onEvent("val:voice_result", JSONObject().put("text", text).put("final", false).toString())
                        }
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                }
                recognizer = sr
                sr.startListening(intent)
            }
        }
    }

    fun stopListening() {
        mainHandler.post { stopListeningInternal() }
    }

    private fun stopListeningInternal() {
        runCatching {
            recognizer?.stopListening()
            recognizer?.destroy()
            recognizer = null
        }
    }

    @SuppressLint("MissingPermission")
    fun startWavRecording(filename: String): String {
        if (isRecordingWav.get()) return "ERROR: Already recording"
        val dir = if (Environment.isExternalStorageManager()) {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "VAL_OS/voice_wav")
        } else {
            File(context.filesDir, "voice_wav")
        }
        if (!dir.exists()) dir.mkdirs()
        val safe = filename.replace(Regex("[^a-zA-Z0-9_.-]"), "_")
        val outFile = File(dir, if (safe.endsWith(".wav")) safe else "$safe.wav")
        currentWavPath = outFile.absolutePath

        val sampleRate = 48000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            return "ERROR: Mic init failed"
        }

        isRecordingWav.set(true)
        wavThread = Thread {
            var totalAudioLen = 0L
            try {
                FileOutputStream(outFile).use { fos ->
                    fos.write(ByteArray(44))
                    val buf = ByteArray(minBuf)
                    recorder.startRecording()
                    while (isRecordingWav.get()) {
                        val read = recorder.read(buf, 0, buf.size)
                        if (read > 0) {
                            fos.write(buf, 0, read)
                            totalAudioLen += read
                        }
                    }
                }
                writeWavHeader(outFile, totalAudioLen, sampleRate)
            } catch (_: Exception) {
            } finally {
                runCatching { recorder.stop(); recorder.release() }
            }
        }.also { it.start() }
        return "OK:$currentWavPath"
    }

    fun stopWavRecording(): String {
        isRecordingWav.set(false)
        runCatching { wavThread?.join(1500) }
        wavThread = null
        return currentWavPath
    }

    private fun writeWavHeader(file: File, audioLen: Long, sampleRate: Int) {
        val totalDataLen = audioLen + 36
        val byteRate = sampleRate * 2L
        val h = ByteArray(44)
        h[0]='R'.code.toByte(); h[1]='I'.code.toByte(); h[2]='F'.code.toByte(); h[3]='F'.code.toByte()
        h[4]=(totalDataLen and 0xff).toByte(); h[5]=((totalDataLen shr 8) and 0xff).toByte()
        h[6]=((totalDataLen shr 16) and 0xff).toByte(); h[7]=((totalDataLen shr 24) and 0xff).toByte()
        h[8]='W'.code.toByte(); h[9]='A'.code.toByte(); h[10]='V'.code.toByte(); h[11]='E'.code.toByte()
        h[12]='f'.code.toByte(); h[13]='m'.code.toByte(); h[14]='t'.code.toByte(); h[15]=' '.code.toByte()
        h[16]=16; h[20]=1; h[22]=1
        h[24]=(sampleRate and 0xff).toByte(); h[25]=((sampleRate shr 8) and 0xff).toByte()
        h[26]=((sampleRate shr 16) and 0xff).toByte(); h[27]=((sampleRate shr 24) and 0xff).toByte()
        h[28]=(byteRate and 0xff).toByte(); h[29]=((byteRate shr 8) and 0xff).toByte()
        h[30]=((byteRate shr 16) and 0xff).toByte(); h[31]=((byteRate shr 24) and 0xff).toByte()
        h[32]=2; h[34]=16
        h[36]='d'.code.toByte(); h[37]='a'.code.toByte(); h[38]='t'.code.toByte(); h[39]='a'.code.toByte()
        h[40]=(audioLen and 0xff).toByte(); h[41]=((audioLen shr 8) and 0xff).toByte()
        h[42]=((audioLen shr 16) and 0xff).toByte(); h[43]=((audioLen shr 24) and 0xff).toByte()
        RandomAccessFile(file, "rw").use { raf -> raf.seek(0); raf.write(h) }
    }

    fun shutdown() {
        stopListening()
        stopWavRecording()
    }
}

// ==================== 3. WI-FI LAN & UDP RADAR ENGINE (ESP32-S3 CSI HOOK) ====================
class VALRadarEngine(private val onEvent: (String, String) -> Unit) {
    private val running = AtomicBoolean(false)
    private var udpSocket: DatagramSocket? = null
    private val pool = Executors.newCachedThreadPool()

    fun getNetworkIps(): JSONObject {
        val obj = JSONObject()
        var wifiIp = ""
        var tailscaleIp = ""
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address) {
                        val ip = a.hostAddress ?: ""
                        if (ip.startsWith("100.")) tailscaleIp = ip
                        else if (ip.startsWith("192.168.") || ip.startsWith("10.")) wifiIp = ip
                    }
                }
            }
        }
        obj.put("lanIp", wifiIp)
        obj.put("tailscaleIp", tailscaleIp)
        return obj
    }

    fun scanLanDevices() {
        pool.execute {
            val ips = getNetworkIps()
            val lan = ips.optString("lanIp", "")
            val found = JSONArray()
            if (lan.count { it == '.' } == 3) {
                val prefix = lan.substringBeforeLast('.') + "."
                val latches = mutableListOf<java.util.concurrent.Future<*>>()
                for (i in 1..254) {
                    val host = prefix + i
                    latches.add(pool.submit {
                        runCatching {
                            val addr = InetAddress.getByName(host)
                            if (addr.isReachable(180)) {
                                synchronized(found) {
                                    found.put(JSONObject().put("ip", host).put("host", addr.hostName))
                                }
                            }
                        }
                    })
                }
                latches.forEach { runCatching { it.get() } }
            }
            onEvent("val:lan_scan", found.toString())
        }
    }

    fun startUdpListener(port: Int = 5500): Boolean {
        stopUdpListener()
        return try {
            val sock = DatagramSocket(port)
            udpSocket = sock
            running.set(true)
            pool.execute {
                val buf = ByteArray(2048)
                val pkt = DatagramPacket(buf, buf.size)
                while (running.get() && !sock.isClosed) {
                    try {
                        sock.receive(pkt)
                        val msg = String(pkt.data, 0, pkt.length)
                        val payload = JSONObject()
                            .put("from", pkt.address.hostAddress ?: "")
                            .put("data", msg)
                        onEvent("val:udp_radar", payload.toString())
                    } catch (_: Exception) {
                        break
                    }
                }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    fun stopUdpListener() {
        running.set(false)
        runCatching { udpSocket?.close() }
        udpSocket = null
    }
}

// ==================== 4. SCREEN VISION & CROP/ZOOM ENGINE (ANDROID 14 SAFE) ====================
class VALScreenVision(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var width = 0
    private var height = 0

    fun isReady(): Boolean = projection != null

    fun attachProjection(mp: MediaProjection) {
        release()
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                release()
            }
        }, mainHandler)

        val dm = context.resources.displayMetrics
        width = dm.widthPixels / 2
        height = dm.heightPixels / 2
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mp.createVirtualDisplay(
            "VALScreenVision", width, height, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, null
        )
    }

    fun captureBase64(cropX: Float, cropY: Float, cropW: Float, cropH: Float, quality: Int = 75): String {
        val reader = imageReader ?: return "ERROR: Screen vision not authorized"
        val img = reader.acquireLatestImage() ?: return "ERROR: No frame yet"
        return try {
            val plane = img.planes[0]
            val buf = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width
            val fullBmp = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
            fullBmp.copyPixelsFromBuffer(buf)

            val cx = (cropX.coerceIn(0f, 0.99f) * width).toInt()
            val cy = (cropY.coerceIn(0f, 0.99f) * height).toInt()
            val cw = (cropW.coerceIn(0.05f, 1f) * width).toInt().coerceAtMost(width - cx)
            val ch = (cropH.coerceIn(0.05f, 1f) * height).toInt().coerceAtMost(height - cy)

            val cropped = Bitmap.createBitmap(fullBmp, cx, cy, cw.coerceAtLeast(1), ch.coerceAtLeast(1))
            fullBmp.recycle()
            val baos = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 95), baos)
            cropped.recycle()
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            "ERROR: ${e.message}"
        } finally {
            img.close()
        }
    }

    fun release() {
        val vd = virtualDisplay
        val ir = imageReader
        val mp = projection
        virtualDisplay = null
        imageReader = null
        projection = null
        runCatching { vd?.release() }
        runCatching { ir?.close() }
        runCatching { mp?.stop() }
    }
}
