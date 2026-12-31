package com.localai.app.engine

import android.content.Context
import com.localai.app.safety.SystemSafetyGuard
import com.localai.app.server.LocalApiServerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

data class ChatMessageDto(
    val role: String,
    val content: String
)

data class GenerationResult(
    val ok: Boolean,
    val content: String,
    val reasoning: String = "",
    val tokensPerSecond: Double = 0.0,
    val totalTokens: Int = 0,
    val error: String? = null
)

/**
 * 100% on-device native llama.cpp inference engine with active hardware fail-safes:
 * - Pre-flight RAM, thermal, and battery check before loading any model.
 * - Live 2-second watchdog that auto-kills llama-server if free RAM < 1.5 GB,
 *   Android enters lowMemory, thermal hits SEVERE+, battery <= 8% unplugged,
 *   or idle > 10 minutes.
 * - Lock-free emergencyKillSync() hooked into onTrimMemory, onLowMemory,
 *   uncaught exceptions, and the 1-tap Kill button.
 */
object LocalInferenceEngine {

    private val lifecycleMutex = Mutex()
    private val logLock = Any()
    private val recentLogs = ArrayDeque<String>(160)

    @Volatile
    private var serverProcess: Process? = null

    @Volatile
    private var watchdogThread: Thread? = null

    @Volatile
    private var loadedModelPath: String = ""

    @Volatile
    private var loadedCtxSize: Int = 0

    @Volatile
    private var loadedKvCache: String = ""

    @Volatile
    private var loadedThreads: Int = 0

    @Volatile
    private var loadedPort: Int = 18081

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var generationCancelled: Boolean = false

    @Volatile
    private var lastActivityMs: Long = System.currentTimeMillis()

    @Volatile
    private var failSafeCallback: ((String) -> Unit)? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(600, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    fun setFailSafeListener(listener: ((String) -> Unit)?) {
        failSafeCallback = listener
    }

    fun currentModelName(): String {
        return if (loadedModelPath.isNotBlank()) File(loadedModelPath).name else "none"
    }

    fun isModelLoaded(): Boolean {
        val proc = serverProcess
        return proc != null && proc.isAlive && loadedModelPath.isNotBlank()
    }

    fun currentStatus(): String {
        val proc = serverProcess
        return if (proc != null && proc.isAlive && loadedModelPath.isNotBlank()) {
            "Loaded: ${File(loadedModelPath).name} (ctx=$loadedCtxSize, kv=$loadedKvCache, ${loadedThreads}T)"
        } else {
            "Not loaded (0 MB model RAM used)"
        }
    }

    fun getRecentLogs(): String {
        synchronized(logLock) {
            return recentLogs.joinToString("\n")
        }
    }

    private fun appendLog(line: String) {
        synchronized(logLock) {
            if (recentLogs.size >= 150) recentLogs.removeFirst()
            recentLogs.addLast(line)
        }
    }

    fun stopGeneration() {
        generationCancelled = true
        runCatching { activeCall?.cancel() }
        activeCall = null
    }

    /**
     * Lock-free emergency kill switch called by onTrimMemory, onLowMemory,
     * the live RAM/thermal watchdog, uncaught exception handler, or the UI Free RAM button.
     */
    fun emergencyKillSync(context: Context, reason: String, recordBanner: Boolean = true) {
        appendLog("[FAIL-SAFE] $reason")
        generationCancelled = true
        runCatching { activeCall?.cancel() }
        activeCall = null

        val proc = serverProcess
        serverProcess = null
        loadedModelPath = ""
        loadedCtxSize = 0
        loadedKvCache = ""
        loadedThreads = 0

        val wd = watchdogThread
        watchdogThread = null
        runCatching { wd?.interrupt() }

        if (proc != null) {
            runCatching { proc.destroyForcibly() }
        }
        runCatching {
            SystemSafetyGuard.markEngineRunning(context, false)
            if (recordBanner) {
                SystemSafetyGuard.recordFailSafeEvent(context, reason)
            }
        }
        if (recordBanner) {
            runCatching { failSafeCallback?.invoke(reason) }
        }
    }

    suspend fun ensureLoaded(
        context: Context,
        config: LocalAiConfig,
        onStatus: ((String) -> Unit)? = null
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            val appCtx = context.applicationContext
            val file = File(config.modelPath)
            if (config.modelPath.isBlank() || !file.exists() || file.length() < 1_000_000L) {
                return@withLock false to "No .gguf model found. Open the Models tab to download an 8B, 12B, or 14B abliterated model."
            }

            val safeThreads = config.threads.coerceIn(2, 6)
            val modelGb = file.length() / (1024.0 * 1024.0 * 1024.0)
            // Auto-cap context to 4096 for 14B models if user left 8192+ selected from an 8B model
            val effectiveCtx = if (modelGb >= 7.2 && config.contextSize > 6144) 4096 else config.contextSize
            val effectiveKv = if (modelGb >= 7.2 && config.kvCacheType == "f16") "q4_0" else config.kvCacheType

            val existing = serverProcess
            if (existing != null && existing.isAlive &&
                loadedModelPath == config.modelPath &&
                loadedCtxSize == effectiveCtx &&
                loadedKvCache == effectiveKv &&
                loadedThreads == safeThreads &&
                loadedPort == config.internalLlamaPort &&
                checkHealth(config.internalLlamaPort) == HealthState.OK
            ) {
                lastActivityMs = System.currentTimeMillis()
                return@withLock true to "Ready: ${file.name}"
            }

            stopServerLocked(appCtx)

            // Pre-flight hardware safety check (RAM, thermal, battery)
            val health = SystemSafetyGuard.readHealth(appCtx, file.parentFile)
            val verdict = SystemSafetyGuard.checkCanLoadModel(health, file.length(), effectiveCtx)
            if (!verdict.allowed) {
                appendLog("[FAIL-SAFE] ${verdict.reason}")
                return@withLock false to verdict.reason
            }

            val nativeDir = File(appCtx.applicationInfo.nativeLibraryDir)
            val serverBin = File(nativeDir, "libllama_server.so")
            if (!serverBin.exists()) {
                return@withLock false to "Native llama.cpp binary missing in ${nativeDir.absolutePath}. Reinstall APK."
            }

            val port = config.internalLlamaPort
            val cmd = mutableListOf(
                serverBin.absolutePath,
                "--model", file.absolutePath,
                "--host", "127.0.0.1",
                "--port", port.toString(),
                "--ctx-size", effectiveCtx.toString(),
                "--threads", safeThreads.toString(),
                "--threads-batch", safeThreads.toString(),
                "--parallel", "1",
                "--batch-size", "256",
                "--ubatch-size", "128",
                "--flash-attn", "on",
                "--cache-type-k", effectiveKv,
                "--cache-type-v", effectiveKv,
                "--jinja",
                "--no-webui"
            )

            synchronized(logLock) { recentLogs.clear() }
            appendLog("[LocalAI] Safety check passed (${health.summaryBadge()})")
            appendLog("[LocalAI] Launching llama.cpp b13854 ARM64: ${file.name}")
            appendLog("[LocalAI] Safe flags: ctx=$effectiveCtx kv=$effectiveKv threads=$safeThreads")
            onStatus?.invoke("Loading ${file.name} safely (ctx=$effectiveCtx, kv=$effectiveKv)...")

            // Mark dirty before spawning so an OS reboot/OOM triggers Safe Mode next launch
            SystemSafetyGuard.markEngineRunning(appCtx, true)

            try {
                val pb = ProcessBuilder(cmd)
                    .directory(nativeDir)
                    .redirectErrorStream(true)
                val env = pb.environment()
                env["LD_LIBRARY_PATH"] = nativeDir.absolutePath
                env["GGML_BACKEND_PATH"] = nativeDir.absolutePath
                env["HOME"] = appCtx.filesDir.absolutePath
                env["TMPDIR"] = appCtx.cacheDir.absolutePath

                val proc = pb.start()
                serverProcess = proc
                lastActivityMs = System.currentTimeMillis()
                startWatchdogLocked(appCtx, proc)

                Thread {
                    runCatching {
                        BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                            var line: String?
                            while (reader.readLine().also { line = it } != null) {
                                line?.let { appendLog(it) }
                            }
                        }
                    }
                }.apply {
                    isDaemon = true
                    name = "llama-server-logs"
                    start()
                }

                val deadline = System.currentTimeMillis() + 90_000L
                var lastHealth = HealthState.UNREACHABLE
                while (System.currentTimeMillis() < deadline) {
                    if (serverProcess == null || !proc.isAlive) {
                        val exit = runCatching { proc.exitValue() }.getOrDefault(-1)
                        val tail = getRecentLogs().lines().takeLast(6).joinToString(" | ")
                        stopServerLocked(appCtx)
                        val hint = if (exit == 137 || exit == 9) {
                            "Stopped safely due to RAM limit. Try an 8B model, IQ4_XS quant, KV cache q4_0, or ctx 4096."
                        } else {
                            "llama-server stopped ($exit): $tail"
                        }
                        return@withLock false to hint
                    }

                    lastHealth = checkHealth(port)
                    when (lastHealth) {
                        HealthState.OK -> {
                            loadedModelPath = config.modelPath
                            loadedCtxSize = effectiveCtx
                            loadedKvCache = effectiveKv
                            loadedThreads = safeThreads
                            loadedPort = port
                            lastActivityMs = System.currentTimeMillis()
                            return@withLock true to "Loaded ${file.name} safely on-device (llama.cpp ARM64)"
                        }
                        HealthState.LOADING -> {
                            onStatus?.invoke("Mapping ${file.name} into RAM (fail-safe active)...")
                        }
                        HealthState.UNREACHABLE -> {
                            onStatus?.invoke("Starting llama.cpp ARM64 engine...")
                        }
                    }
                    delay(350L)
                }

                stopServerLocked(appCtx)
                false to "Timed out waiting for ${file.name} to initialize (last state: $lastHealth)."
            } catch (t: Throwable) {
                stopServerLocked(appCtx)
                false to "Failed to start llama.cpp engine: ${t.message ?: t.javaClass.simpleName}"
            }
        }
    }

    private fun startWatchdogLocked(appCtx: Context, watchedProc: Process) {
        runCatching { watchdogThread?.interrupt() }
        val startedAt = System.currentTimeMillis()
        val wd = Thread {
            var consecutiveTrips = 0
            while (!Thread.currentThread().isInterrupted && watchedProc.isAlive && serverProcess === watchedProc) {
                try {
                    Thread.sleep(2000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (serverProcess !== watchedProc || !watchedProc.isAlive) break

                // Allow 20s startup grace period while Linux reclaims cached apps for mmap
                val uptimeMs = System.currentTimeMillis() - startedAt
                if (uptimeMs >= SystemSafetyGuard.STARTUP_GRACE_PERIOD_MS) {
                    val health = SystemSafetyGuard.readHealth(appCtx)
                    val tripReason = SystemSafetyGuard.checkRuntimeTripReason(health)
                    if (tripReason != null) {
                        consecutiveTrips++
                        if (consecutiveTrips >= SystemSafetyGuard.WATCHDOG_CONSECUTIVE_TRIPS_REQUIRED) {
                            emergencyKillSync(appCtx, tripReason, recordBanner = true)
                            break
                        }
                    } else {
                        consecutiveTrips = 0
                    }
                }

                // Auto-unload after 15 minutes idle (unless user explicitly enabled Local API Server)
                val idleMs = System.currentTimeMillis() - lastActivityMs
                if (idleMs > SystemSafetyGuard.IDLE_AUTO_UNLOAD_MS && !LocalApiServerService.isRunning) {
                    emergencyKillSync(
                        appCtx,
                        "Auto-unloaded model after 15 min idle to save RAM & battery.",
                        recordBanner = false
                    )
                    break
                }
            }
        }.apply {
            isDaemon = true
            name = "localai-safety-watchdog"
            start()
        }
        watchdogThread = wd
    }

    suspend fun streamChatCompletion(
        context: Context,
        config: LocalAiConfig,
        messages: List<ChatMessageDto>,
        temperature: Double = config.temperature.toDouble(),
        maxTokens: Int = config.maxTokens,
        enableThinking: Boolean = config.enableThinking,
        onStatus: ((String) -> Unit)? = null,
        onToken: (contentDelta: String, reasoningDelta: String, tokensPerSec: Double) -> Unit
    ): GenerationResult {
        val (ok, msg) = ensureLoaded(context, config, onStatus)
        if (!ok) {
            return GenerationResult(ok = false, content = "", error = msg)
        }

        return withContext(Dispatchers.IO) {
            generationCancelled = false
            lastActivityMs = System.currentTimeMillis()

            val msgArray = JSONArray()
            for (m in messages) {
                msgArray.put(
                    JSONObject()
                        .put("role", m.role)
                        .put("content", m.content)
                )
            }

            val payload = JSONObject()
                .put("model", currentModelName())
                .put("messages", msgArray)
                .put("temperature", temperature.coerceIn(0.0, 1.5))
                .put("top_p", 0.92)
                .put("top_k", 40)
                .put("max_tokens", maxTokens)
                .put("stream", true)
                .put("timings_per_token", true)

            if (!enableThinking) {
                payload.put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            }

            val req = Request.Builder()
                .url("http://127.0.0.1:${config.internalLlamaPort}/v1/chat/completions")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()

            val call = httpClient.newCall(req)
            activeCall = call

            val contentSb = StringBuilder()
            val reasoningSb = StringBuilder()
            var tokenCount = 0
            val startedAt = System.currentTimeMillis()
            var firstTokenAt = 0L
            var reportedTps = 0.0

            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val errBody = resp.body?.string().orEmpty().take(300)
                        return@withContext GenerationResult(
                            ok = false,
                            content = "",
                            error = "Local llama-server HTTP ${resp.code}: $errBody"
                        )
                    }

                    val body = resp.body ?: return@withContext GenerationResult(
                        ok = false,
                        content = "",
                        error = "Empty response from local llama-server"
                    )

                    BufferedReader(InputStreamReader(body.byteStream())).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            if (generationCancelled) break
                            lastActivityMs = System.currentTimeMillis()
                            val raw = line?.trim().orEmpty()
                            if (!raw.startsWith("data:")) continue
                            val data = raw.removePrefix("data:").trim()
                            if (data == "[DONE]" || data.isEmpty()) break

                            val obj = runCatching { JSONObject(data) }.getOrNull() ?: continue
                            val timings = obj.optJSONObject("timings")
                            if (timings != null) {
                                val tps = timings.optDouble("predicted_per_second", 0.0)
                                if (tps > 0.0) reportedTps = tps
                            }

                            val choices = obj.optJSONArray("choices") ?: continue
                            if (choices.length() == 0) continue
                            val delta = choices.getJSONObject(0).optJSONObject("delta") ?: continue

                            val cDelta = if (delta.isNull("content")) "" else delta.optString("content", "")
                            val rDelta = if (delta.isNull("reasoning_content")) "" else delta.optString("reasoning_content", "")

                            if (cDelta.isNotEmpty() || rDelta.isNotEmpty()) {
                                if (firstTokenAt == 0L) firstTokenAt = System.currentTimeMillis()
                                tokenCount++
                                if (cDelta.isNotEmpty()) contentSb.append(cDelta)
                                if (rDelta.isNotEmpty()) reasoningSb.append(rDelta)

                                val elapsedSec = ((System.currentTimeMillis() - firstTokenAt).coerceAtLeast(1L)) / 1000.0
                                val tps = if (reportedTps > 0.0) reportedTps else (tokenCount / elapsedSec)
                                onToken(cDelta, rDelta, tps)
                            }
                        }
                    }
                }

                val elapsedSec = ((System.currentTimeMillis() - (if (firstTokenAt > 0L) firstTokenAt else startedAt)).coerceAtLeast(1L)) / 1000.0
                val finalTps = if (reportedTps > 0.0) reportedTps else (tokenCount / elapsedSec)
                GenerationResult(
                    ok = true,
                    content = contentSb.toString(),
                    reasoning = reasoningSb.toString(),
                    tokensPerSecond = finalTps,
                    totalTokens = tokenCount
                )
            } catch (t: Throwable) {
                if (generationCancelled) {
                    GenerationResult(
                        ok = true,
                        content = contentSb.toString(),
                        reasoning = reasoningSb.toString(),
                        tokensPerSecond = reportedTps,
                        totalTokens = tokenCount
                    )
                } else {
                    GenerationResult(
                        ok = false,
                        content = contentSb.toString(),
                        error = t.message ?: t.javaClass.simpleName
                    )
                }
            } finally {
                activeCall = null
                lastActivityMs = System.currentTimeMillis()
            }
        }
    }

    suspend fun completeOneShot(
        context: Context,
        config: LocalAiConfig,
        messages: List<ChatMessageDto>,
        temperature: Double = 0.2,
        maxTokens: Int = 1024
    ): String {
        val res = streamChatCompletion(
            context = context,
            config = config,
            messages = messages,
            temperature = temperature,
            maxTokens = maxTokens,
            enableThinking = false,
            onToken = { _, _, _ -> }
        )
        if (!res.ok) throw IllegalStateException(res.error ?: "Local inference failed")
        return stripThinkBlocks(res.content).trim()
    }

    fun stripThinkBlocks(raw: String): String {
        return raw
            .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<thought>[\\s\\S]*?</thought>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<\\|thought\\|>[\\s\\S]*?<\\|/thought\\|>", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    suspend fun release(context: Context? = null) = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            stopServerLocked(context?.applicationContext)
        }
    }

    private fun stopServerLocked(appCtx: Context?) {
        stopGeneration()
        val wd = watchdogThread
        watchdogThread = null
        runCatching { wd?.interrupt() }

        val proc = serverProcess
        serverProcess = null
        loadedModelPath = ""
        loadedCtxSize = 0
        loadedKvCache = ""
        loadedThreads = 0
        if (proc != null) {
            runCatching { proc.destroy() }
            runCatching {
                if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }
        if (appCtx != null) {
            runCatching { SystemSafetyGuard.markEngineRunning(appCtx, false) }
        }
    }

    private enum class HealthState { OK, LOADING, UNREACHABLE }

    private fun checkHealth(port: Int): HealthState {
        return try {
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/health")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                when (resp.code) {
                    200 -> HealthState.OK
                    503 -> HealthState.LOADING
                    else -> HealthState.UNREACHABLE
                }
            }
        } catch (_: Throwable) {
            HealthState.UNREACHABLE
        }
    }
}
