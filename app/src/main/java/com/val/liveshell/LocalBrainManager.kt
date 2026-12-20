package com.`val`.liveshell

import android.app.ActivityManager
import android.content.Context
import android.os.Environment
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class LocalBrainManager(private val context: Context) {
    private var serverProcess: Process? = null
    private var currentModel: String = ""
    private var serverPort: Int = 8090
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var sleepRunnable: Runnable? = null

    fun getModelsDir(): File {
        val dir = if (Environment.isExternalStorageManager()) {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "VAL_OS/models")
        } else {
            File(context.filesDir, "models")
        }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun listModels(): String {
        val arr = JSONArray()
        getModelsDir().listFiles()?.filter { it.isFile && it.name.endsWith(".gguf", true) }?.forEach { f ->
            val obj = JSONObject()
            obj.put("name", f.name)
            obj.put("sizeMb", f.length() / (1024 * 1024))
            arr.put(obj)
        }
        return arr.toString()
    }

    fun getBrainStatus(): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val running = serverProcess?.isAlive == true
        if (!running) currentModel = ""
        return JSONObject().apply {
            put("running", running)
            put("model", currentModel)
            put("port", serverPort)
            put("freeRamMb", mi.availMem / (1024 * 1024))
            put("totalRamMb", mi.totalMem / (1024 * 1024))
        }.toString()
    }

    fun loadModel(filename: String, ctxSize: Int = 4096, threads: Int = 6, autoSleepMin: Int = 3): String {
        return try {
            val modelFile = File(getModelsDir(), filename)
            if (!modelFile.exists()) return "ERROR: Model not found: $filename"

            val binary = File(context.applicationInfo.nativeLibraryDir, "libval_llama.so")
            if (!binary.exists()) return "ERROR: libval_llama.so missing in APK"

            unloadModel()

            val pb = ProcessBuilder(
                binary.absolutePath,
                "-m", modelFile.absolutePath,
                "--host", "127.0.0.1",
                "--port", serverPort.toString(),
                "-t", threads.toString(),
                "-c", ctxSize.toString(),
                "--cache-type-k", "q8_0",
                "--cache-type-v", "q8_0"
            )
            pb.redirectErrorStream(true)
            serverProcess = pb.start()
            currentModel = filename
            resetAutoSleep(autoSleepMin)
            "OK: Loaded $filename on 127.0.0.1:$serverPort"
        } catch (e: Exception) {
            "ERROR: ${e.message}"
        }
    }

    fun touchActivity(autoSleepMin: Int = 3) {
        if (serverProcess?.isAlive == true) resetAutoSleep(autoSleepMin)
    }

    private fun resetAutoSleep(minutes: Int) {
        sleepRunnable?.let { mainHandler.removeCallbacks(it) }
        if (minutes <= 0) return
        sleepRunnable = Runnable { unloadModel() }
        mainHandler.postDelayed(sleepRunnable!!, minutes * 60_000L)
    }

    fun unloadModel(): String {
        sleepRunnable?.let { mainHandler.removeCallbacks(it) }
        return try {
            serverProcess?.destroyForcibly()
            serverProcess = null
            currentModel = ""
            "OK: Unloaded (0 MB RAM)"
        } catch (e: Exception) {
            "ERROR: ${e.message}"
        }
    }

    fun downloadModel(urlStr: String, filename: String, onStatus: (String) -> Unit) {
        ioExecutor.execute {
            try {
                val outFile = File(getModelsDir(), filename)
                val existingBytes = if (outFile.exists()) outFile.length() else 0L
                val conn = URL(urlStr).openConnection() as HttpURLConnection
                if (existingBytes > 0) conn.setRequestProperty("Range", "bytes=$existingBytes-")
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                val code = conn.responseCode
                if (code == 416) {
                    onStatus("DONE:$filename")
                    return@execute
                }
                val append = (code == 206 && existingBytes > 0)
                val total = conn.contentLengthLong + if (append) existingBytes else 0L
                var downloaded = if (append) existingBytes else 0L
                var lastPct = -1

                conn.inputStream.use { input ->
                    FileOutputStream(outFile, append).use { output ->
                        val buf = ByteArray(65536)
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) {
                            output.write(buf, 0, n)
                            downloaded += n
                            if (total > 0) {
                                val pct = ((downloaded * 100) / total).toInt()
                                if (pct != lastPct && pct % 2 == 0) {
                                    lastPct = pct
                                    onStatus("PROGRESS:$pct")
                                }
                            }
                        }
                    }
                }
                onStatus("DONE:$filename")
            } catch (e: Exception) {
                onStatus("ERROR:${e.message}")
            }
        }
    }
}
