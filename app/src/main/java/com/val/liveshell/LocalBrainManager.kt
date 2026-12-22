package com.`val`.liveshell

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class LocalBrainManager(private val context: Context) {
    private val processLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VAL-BrainIO").apply { isDaemon = true }
    }
    private val inferExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VAL-BrainInfer").apply { isDaemon = true }
    }

    @Volatile private var serverProcess: Process? = null
    @Volatile private var currentModel: String = ""
    @Volatile private var serverPort: Int = 8090
    @Volatile private var serverReady: Boolean = false
    @Volatile private var lastError: String = ""
    @Volatile private var currentAutoSleepMin: Int = 3
    @Volatile private var loadedAtMs: Long = 0L
    @Volatile private var lastInferMs: Long = 0L
    private val totalCalls = AtomicLong(0L)

    private var sleepRunnable: Runnable? = null
    private val logBuffer = ArrayDeque<String>()
    private val maxLogLines = 60

    fun getModelsDir(): File {
        val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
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
            obj.put("path", f.absolutePath)
            arr.put(obj)
        }
        return arr.toString()
    }

    fun isReady(): Boolean {
        val proc = serverProcess
        return proc != null && proc.isAlive && serverReady
    }

    fun getLastLogs(maxLines: Int = 40): String {
        val arr = JSONArray()
        synchronized(logBuffer) {
            val all = logBuffer.toList()
            val start = (all.size - maxLines.coerceIn(1, maxLogLines)).coerceAtLeast(0)
            for (i in start until all.size) arr.put(all[i])
        }
        return arr.toString()
    }

    fun getBrainStatus(): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val running = serverProcess?.isAlive == true
        if (!running) {
            currentModel = ""
            serverReady = false
        }
        val tail = synchronized(logBuffer) { logBuffer.lastOrNull() ?: "" }
        return JSONObject().apply {
            put("running", running)
            put("ready", running && serverReady)
            put("model", currentModel)
            put("port", serverPort)
            put("modelsDir", getModelsDir().absolutePath)
            put("autoSleepMin", currentAutoSleepMin)
            put("loadedAtMs", if (running) loadedAtMs else 0L)
            put("lastInferMs", lastInferMs)
            put("totalCalls", totalCalls.get())
            put("lastError", lastError)
            put("lastLog", tail)
            put("freeRamMb", mi.availMem / (1024 * 1024))
            put("totalRamMb", mi.totalMem / (1024 * 1024))
        }.toString()
    }

    fun loadModel(filename: String, ctxSize: Int = 4096, threads: Int = 6, autoSleepMin: Int = 3): String {
        return try {
            val safeFile = File(filename).name
            val modelFile = File(getModelsDir(), safeFile)
            if (!modelFile.exists()) return "ERROR: Model not found: ${modelFile.absolutePath}"

            val binary = File(context.applicationInfo.nativeLibraryDir, "libval_llama.so")
            if (!binary.exists()) return "ERROR: libval_llama.so missing in APK"

            val safeCtx = ctxSize.coerceIn(512, 16384)
            val safeThreads = threads.coerceIn(1, 8)

            synchronized(processLock) {
                unloadModelLocked()
                synchronized(logBuffer) { logBuffer.clear() }
                lastError = ""
                serverReady = false
                currentAutoSleepMin = autoSleepMin

                val pb = ProcessBuilder(
                    binary.absolutePath,
                    "-m", modelFile.absolutePath,
                    "--host", "127.0.0.1",
                    "--port", serverPort.toString(),
                    "-t", safeThreads.toString(),
                    "-c", safeCtx.toString(),
                    "--cache-type-k", "q8_0",
                    "--cache-type-v", "q8_0"
                )
                pb.redirectErrorStream(true)
                val proc = pb.start()
                serverProcess = proc
                currentModel = safeFile
                loadedAtMs = System.currentTimeMillis()
                resetAutoSleep(autoSleepMin)

                startLogDrainThread(proc)
                startHealthPoller(proc)
            }
            "OK: Starting $safeFile on 127.0.0.1:$serverPort"
        } catch (e: Exception) {
            lastError = e.message ?: "load_failed"
            "ERROR: ${e.message}"
        }
    }

    fun checkHealthSync(timeoutMs: Int = 1500): Boolean {
        val proc = serverProcess ?: return false
        if (!proc.isAlive) return false
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://127.0.0.1:$serverPort/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
            }
            val code = conn.responseCode
            val ok = (code == 200)
            if (ok && serverProcess === proc) serverReady = true
            ok
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Synchronous local OpenAI-compatible chat completion call against libval_llama.so.
     * Call from a background thread (or use askLocalAsync).
     */
    fun askLocal(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = 512,
        temperature: Double = 0.2,
        timeoutMs: Int = 60_000,
        stripThink: Boolean = true
    ): String {
        val proc = serverProcess
        if (proc == null || !proc.isAlive) {
            return JSONObject().apply {
                put("ok", false)
                put("error", "MODEL_NOT_LOADED")
            }.toString()
        }
        if (!serverReady && !checkHealthSync(1500)) {
            return JSONObject().apply {
                put("ok", false)
                put("error", "MODEL_LOADING")
                put("lastError", lastError)
            }.toString()
        }

        touchCurrentActivity()
        val startMs = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        return try {
            val messages = JSONArray().apply {
                if (systemPrompt.isNotBlank()) {
                    put(JSONObject().put("role", "system").put("content", systemPrompt))
                }
                put(JSONObject().put("role", "user").put("content", userPrompt))
            }
            val payload = JSONObject().apply {
                put("messages", messages)
                put("max_tokens", maxTokens.coerceIn(16, 4096))
                put("temperature", temperature.coerceIn(0.0, 2.0))
                put("stream", false)
            }.toString()

            conn = (URL("http://127.0.0.1:$serverPort/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = timeoutMs.coerceIn(5000, 180_000)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload)
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val elapsed = System.currentTimeMillis() - startMs
            lastInferMs = elapsed
            touchCurrentActivity()

            if (code !in 200..299) {
                lastError = "HTTP_$code: ${body.take(180)}"
                return JSONObject().apply {
                    put("ok", false)
                    put("httpCode", code)
                    put("error", lastError)
                    put("ms", elapsed)
                }.toString()
            }

            totalCalls.incrementAndGet()
            val root = JSONObject(body)
            val choice = root.optJSONArray("choices")?.optJSONObject(0)
            val rawContent = choice?.optJSONObject("message")?.optString("content", "")
                ?: choice?.optString("text", "")
                ?: ""
            val finishReason = choice?.optString("finish_reason", "") ?: ""
            val usage = root.optJSONObject("usage")

            val (cleanReply, thinkText, truncatedThink) = if (stripThink) {
                splitThinkTags(rawContent)
            } else {
                Triple(rawContent.trim(), "", false)
            }

            JSONObject().apply {
                put("ok", true)
                put("model", currentModel)
                put("reply", cleanReply)
                if (thinkText.isNotEmpty()) put("think", thinkText)
                if (truncatedThink) put("truncatedThink", true)
                if (finishReason.isNotEmpty()) put("finishReason", finishReason)
                put("ms", elapsed)
                put("promptTokens", usage?.optInt("prompt_tokens", 0) ?: 0)
                put("completionTokens", usage?.optInt("completion_tokens", 0) ?: 0)
            }.toString()
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startMs
            lastError = e.message ?: "infer_error"
            JSONObject().apply {
                put("ok", false)
                put("error", lastError)
                put("ms", elapsed)
            }.toString()
        } finally {
            conn?.disconnect()
        }
    }

    fun askLocalAsync(
        reqId: String,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = 512,
        temperature: Double = 0.2,
        onResult: (String) -> Unit
    ) {
        inferExecutor.execute {
            val resRaw = askLocal(systemPrompt, userPrompt, maxTokens, temperature)
            val wrapped = try {
                JSONObject(resRaw).put("id", reqId).toString()
            } catch (_: Exception) {
                JSONObject().put("id", reqId).put("ok", false).put("error", "json_wrap_err").toString()
            }
            onResult(wrapped)
        }
    }

    private fun splitThinkTags(raw: String): Triple<String, String, Boolean> {
        val openIdx = raw.indexOf("<think>")
        if (openIdx < 0) return Triple(raw.trim(), "", false)
        val closeIdx = raw.indexOf("</think>", openIdx + 7)
        return if (closeIdx >= 0) {
            val think = raw.substring(openIdx + 7, closeIdx).trim()
            val reply = (raw.substring(0, openIdx) + raw.substring(closeIdx + 8)).trim()
            Triple(reply, think, false)
        } else {
            val think = raw.substring(openIdx + 7).trim()
            val reply = raw.substring(0, openIdx).trim()
            Triple(reply, think, true)
        }
    }

    private fun startLogDrainThread(proc: Process) {
        Thread({
            try {
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val txt = line ?: continue
                        synchronized(logBuffer) {
                            logBuffer.addLast(txt)
                            while (logBuffer.size > maxLogLines) logBuffer.removeFirst()
                        }
                        val low = txt.lowercase()
                        if (low.contains("error") || low.contains("failed to load") || low.contains("unknown model")) {
                            lastError = txt.take(220)
                        }
                        if (low.contains("listening") || low.contains("all slots are idle")) {
                            if (serverProcess === proc) serverReady = true
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (serverProcess === proc && !proc.isAlive) {
                    serverReady = false
                }
            }
        }, "VAL-LlamaLog").apply {
            isDaemon = true
            start()
        }
    }

    private fun startHealthPoller(proc: Process) {
        Thread({
            var attempts = 0
            while (serverProcess === proc && proc.isAlive && !serverReady && attempts < 240) {
                attempts++
                if (checkHealthSync(1200)) break
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "VAL-LlamaHealth").apply {
            isDaemon = true
            start()
        }
    }

    fun touchActivity(autoSleepMin: Int = 3) {
        if (serverProcess?.isAlive == true) {
            currentAutoSleepMin = autoSleepMin
            resetAutoSleep(autoSleepMin)
        }
    }

    private fun touchCurrentActivity() {
        if (serverProcess?.isAlive == true) {
            resetAutoSleep(currentAutoSleepMin)
        }
    }

    private fun resetAutoSleep(minutes: Int) {
        sleepRunnable?.let { mainHandler.removeCallbacks(it) }
        if (minutes <= 0) return
        sleepRunnable = Runnable { unloadModel() }
        mainHandler.postDelayed(sleepRunnable!!, minutes * 60_000L)
    }

    fun unloadModel(): String {
        return synchronized(processLock) {
            unloadModelLocked()
        }
    }

    private fun unloadModelLocked(): String {
        sleepRunnable?.let { mainHandler.removeCallbacks(it) }
        return try {
            serverProcess?.destroyForcibly()
            serverProcess = null
            currentModel = ""
            serverReady = false
            "OK: Unloaded (0 MB RAM)"
        } catch (e: Exception) {
            "ERROR: ${e.message}"
        }
    }

    fun downloadModel(urlStr: String, filename: String, onStatus: (String) -> Unit) {
        ioExecutor.execute {
            try {
                val safeFile = File(filename).name
                val outFile = File(getModelsDir(), safeFile)
                val existingBytes = if (outFile.exists()) outFile.length() else 0L

                var targetUrl = urlStr
                var conn: HttpURLConnection? = null
                var redirects = 0
                while (redirects < 6) {
                    conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 15000
                        readTimeout = 30000
                        if (existingBytes > 0) setRequestProperty("Range", "bytes=$existingBytes-")
                    }
                    val code = conn.responseCode
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        val loc = conn.getHeaderField("Location") ?: break
                        conn.disconnect()
                        targetUrl = URL(URL(targetUrl), loc).toString()
                        redirects++
                    } else {
                        break
                    }
                }

                val activeConn = conn ?: throw Exception("Connection failed")
                val code = activeConn.responseCode
                if (code == 416) {
                    activeConn.disconnect()
                    onStatus("DONE:$safeFile")
                    return@execute
                }
                if (code !in 200..299) {
                    activeConn.disconnect()
                    onStatus("ERROR:HTTP_$code")
                    return@execute
                }

                val append = (code == 206 && existingBytes > 0)
                val total = activeConn.contentLengthLong + if (append) existingBytes else 0L
                var downloaded = if (append) existingBytes else 0L
                var lastPct = -1

                activeConn.inputStream.use { input ->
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
                activeConn.disconnect()
                onStatus("DONE:$safeFile")
            } catch (e: Exception) {
                onStatus("ERROR:${e.message}")
            }
        }
    }

    fun shutdown() {
        unloadModel()
        runCatching { ioExecutor.shutdownNow() }
        runCatching { inferExecutor.shutdownNow() }
    }
}
