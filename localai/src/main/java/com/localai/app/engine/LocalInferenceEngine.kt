package com.localai.app.engine

import android.content.Context
import com.localai.app.agent.ParsedToolCall
import com.localai.app.agent.ToolProtocol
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
    val content: String,
    val imageDataUris: List<String> = emptyList()
)

data class GenerationResult(
    val ok: Boolean,
    val content: String,
    val reasoning: String = "",
    val nativeToolCalls: List<ParsedToolCall> = emptyList(),
    val tokensPerSecond: Double = 0.0,
    val totalTokens: Int = 0,
    val finishReason: String = "",
    val wasStoppedByUser: Boolean = false,
    val error: String? = null
)

/**
 * 100% on-device native llama.cpp inference engine with:
 * - Lower-RAM defaults (batch-size 128, ubatch-size 64, q4_0 KV cache)
 * - Automatic companion mmproj vision loading (with safe fallback if unsupported)
 * - Calibrated 30s grace + 10s debounced hardware safety watchdog
 * - Proper separation of user stop vs fail-safe kill (never returns fake blank ok=true)
 * - Full SSE parsing for content, reasoning_content, reasoning, and native tool_calls
 */
object LocalInferenceEngine {

    private val lifecycleMutex = Mutex()
    private val logLock = Any()
    private val recentLogs = ArrayDeque<String>(200)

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
    private var loadedWithVision: Boolean = false

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var generationCancelled: Boolean = false

    @Volatile
    private var userStoppedGeneration: Boolean = false

    @Volatile
    private var killedByFailSafeReason: String? = null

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

    fun isVisionLoaded(): Boolean {
        return isModelLoaded() && loadedWithVision
    }

    fun currentStatus(): String {
        val proc = serverProcess
        return if (proc != null && proc.isAlive && loadedModelPath.isNotBlank()) {
            val visionTag = if (loadedWithVision) ", vision" else ""
            "Loaded: ${File(loadedModelPath).name} (ctx=$loadedCtxSize, kv=$loadedKvCache, ${loadedThreads}T$visionTag)"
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
            if (recentLogs.size >= 190) recentLogs.removeFirst()
            recentLogs.addLast(line)
        }
    }

    fun stopGeneration() {
        userStoppedGeneration = true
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
        killedByFailSafeReason = reason
        generationCancelled = true
        runCatching { activeCall?.cancel() }
        activeCall = null

        val proc = serverProcess
        serverProcess = null
        loadedModelPath = ""
        loadedCtxSize = 0
        loadedKvCache = ""
        loadedThreads = 0
        loadedWithVision = false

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
                return@withLock false to "No .gguf model found. Open the Models tab to download a low-RAM 3B/4B or 7B/8B abliterated model."
            }

            val safeThreads = config.threads.coerceIn(2, 6)
            val modelGb = file.length() / (1024.0 * 1024.0 * 1024.0)
            // Aggressive RAM-safe caps so larger models don't OOM on Android
            val effectiveCtx = when {
                modelGb >= 6.5 && config.contextSize > 3072 -> 3072
                modelGb >= 5.0 && config.contextSize > 4096 -> 4096
                else -> config.contextSize.coerceIn(1024, 8192)
            }
            val effectiveKv = if (modelGb >= 4.0 && config.kvCacheType == "f16") "q4_0" else config.kvCacheType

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

            val mmprojFile = LocalModelManager.findMmprojForModel(file)
            synchronized(logLock) { recentLogs.clear() }
            appendLog("[LocalAI] Safety check passed (${health.summaryBadge()})")

            // Try with mmproj if present; if it fails early, automatically retry without mmproj
            if (mmprojFile != null) {
                val (okVis, msgVis) = launchServerAttempt(
                    appCtx = appCtx,
                    nativeDir = nativeDir,
                    serverBin = serverBin,
                    modelFile = file,
                    mmprojFile = mmprojFile,
                    port = config.internalLlamaPort,
                    effectiveCtx = effectiveCtx,
                    effectiveKv = effectiveKv,
                    safeThreads = safeThreads,
                    onStatus = onStatus
                )
                if (okVis) return@withLock true to msgVis
                appendLog("[LocalAI] Vision projector startup failed ($msgVis) — retrying text-only without --mmproj...")
                stopServerLocked(appCtx)
            }

            return@withLock launchServerAttempt(
                appCtx = appCtx,
                nativeDir = nativeDir,
                serverBin = serverBin,
                modelFile = file,
                mmprojFile = null,
                port = config.internalLlamaPort,
                effectiveCtx = effectiveCtx,
                effectiveKv = effectiveKv,
                safeThreads = safeThreads,
                onStatus = onStatus
            )
        }
    }

    private suspend fun launchServerAttempt(
        appCtx: Context,
        nativeDir: File,
        serverBin: File,
        modelFile: File,
        mmprojFile: File?,
        port: Int,
        effectiveCtx: Int,
        effectiveKv: String,
        safeThreads: Int,
        onStatus: ((String) -> Unit)?
    ): Pair<Boolean, String> {
        val cmd = mutableListOf(
            serverBin.absolutePath,
            "--model", modelFile.absolutePath,
            "--host", "127.0.0.1",
            "--port", port.toString(),
            "--ctx-size", effectiveCtx.toString(),
            "--threads", safeThreads.toString(),
            "--threads-batch", safeThreads.toString(),
            "--parallel", "1",
            "--batch-size", "128",
            "--ubatch-size", "64",
            "--flash-attn", "on",
            "--cache-type-k", effectiveKv,
            "--cache-type-v", effectiveKv,
            "--jinja",
            "--no-webui"
        )
        if (mmprojFile != null) {
            cmd.add("--mmproj")
            cmd.add(mmprojFile.absolutePath)
        }

        val visionLabel = if (mmprojFile != null) " + Vision" else ""
        appendLog("[LocalAI] Launching llama.cpp b13854 ARM64: ${modelFile.name}$visionLabel")
        appendLog("[LocalAI] Low-RAM flags: ctx=$effectiveCtx kv=$effectiveKv threads=$safeThreads batch=128/64")
        onStatus?.invoke("Loading ${modelFile.name}$visionLabel (ctx=$effectiveCtx, kv=$effectiveKv)...")

        SystemSafetyGuard.markEngineRunning(appCtx, true)

        return try {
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
            killedByFailSafeReason = null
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
                        "Stopped by Android RAM limit (exit $exit). Switch to a 3B/4B model in the Models tab or set Context to 2048."
                    } else {
                        "llama-server stopped ($exit): $tail"
                    }
                    return false to hint
                }

                lastHealth = checkHealth(port)
                when (lastHealth) {
                    HealthState.OK -> {
                        loadedModelPath = modelFile.absolutePath
                        loadedCtxSize = effectiveCtx
                        loadedKvCache = effectiveKv
                        loadedThreads = safeThreads
                        loadedPort = port
                        loadedWithVision = (mmprojFile != null)
                        lastActivityMs = System.currentTimeMillis()
                        return true to "Loaded ${modelFile.name}$visionLabel safely on-device"
                    }
                    HealthState.LOADING -> {
                        onStatus?.invoke("Mapping ${modelFile.name}$visionLabel into RAM...")
                    }
                    HealthState.UNREACHABLE -> {
                        onStatus?.invoke("Starting llama.cpp ARM64 engine...")
                    }
                }
                delay(350L)
            }

            stopServerLocked(appCtx)
            false to "Timed out waiting for ${modelFile.name} to initialize (last state: $lastHealth)."
        } catch (t: Throwable) {
            stopServerLocked(appCtx)
            false to "Failed to start llama.cpp engine: ${t.message ?: t.javaClass.simpleName}"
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
            userStoppedGeneration = false
            killedByFailSafeReason = null
            lastActivityMs = System.currentTimeMillis()

            val visionActive = isVisionLoaded()
            val msgArray = JSONArray()
            for (m in messages) {
                val obj = JSONObject().put("role", m.role)
                if (m.imageDataUris.isNotEmpty() && visionActive) {
                    val contentArr = JSONArray()
                    contentArr.put(
                        JSONObject()
                            .put("type", "text")
                            .put("text", m.content)
                    )
                    for (dataUri in m.imageDataUris) {
                        contentArr.put(
                            JSONObject()
                                .put("type", "image_url")
                                .put("image_url", JSONObject().put("url", dataUri))
                        )
                    }
                    obj.put("content", contentArr)
                } else {
                    obj.put("content", m.content)
                }
                msgArray.put(obj)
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
            val nativeToolBuilders = LinkedHashMap<Int, Pair<StringBuilder, StringBuilder>>()
            var finishReason = ""
            var tokenCount = 0
            val startedAt = System.currentTimeMillis()
            var firstTokenAt = 0L
            var reportedTps = 0.0

            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val errBody = resp.body?.string().orEmpty().take(400)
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
                            val choice0 = choices.getJSONObject(0)
                            val fr = if (choice0.isNull("finish_reason")) "" else choice0.optString("finish_reason", "")
                            if (fr.isNotBlank()) finishReason = fr

                            val delta = choice0.optJSONObject("delta") ?: continue

                            val cDelta = if (delta.isNull("content")) "" else delta.optString("content", "")
                            val rDelta = when {
                                !delta.isNull("reasoning_content") && delta.optString("reasoning_content", "").isNotEmpty() ->
                                    delta.optString("reasoning_content", "")
                                !delta.isNull("reasoning") && delta.optString("reasoning", "").isNotEmpty() ->
                                    delta.optString("reasoning", "")
                                else -> ""
                            }

                            val tcArr = delta.optJSONArray("tool_calls")
                            if (tcArr != null) {
                                for (i in 0 until tcArr.length()) {
                                    val tc = tcArr.optJSONObject(i) ?: continue
                                    val idx = tc.optInt("index", i)
                                    val entry = nativeToolBuilders.getOrPut(idx) { StringBuilder() to StringBuilder() }
                                    val fn = tc.optJSONObject("function")
                                    if (fn != null) {
                                        val nm = if (fn.isNull("name")) "" else fn.optString("name", "")
                                        val ar = if (fn.isNull("arguments")) "" else fn.optString("arguments", "")
                                        if (nm.isNotEmpty()) entry.first.append(nm)
                                        if (ar.isNotEmpty()) entry.second.append(ar)
                                        if (nm.isNotEmpty() || ar.isNotEmpty()) {
                                            if (firstTokenAt == 0L) firstTokenAt = System.currentTimeMillis()
                                            tokenCount++
                                        }
                                    }
                                }
                            }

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

                val parsedNativeCalls = parseNativeToolBuilders(nativeToolBuilders)

                val killReason = killedByFailSafeReason
                if (killReason != null) {
                    return@withContext GenerationResult(
                        ok = false,
                        content = contentSb.toString(),
                        reasoning = reasoningSb.toString(),
                        nativeToolCalls = parsedNativeCalls,
                        finishReason = finishReason,
                        error = killReason
                    )
                }

                if (tokenCount == 0 && contentSb.isEmpty() && reasoningSb.isEmpty() && parsedNativeCalls.isEmpty() && !userStoppedGeneration) {
                    val alive = serverProcess?.isAlive == true
                    val errText = if (!alive) {
                        val tail = getRecentLogs().lines().takeLast(4).joinToString(" | ")
                        "Local model exited unexpectedly during generation (likely Android RAM limit). Switch to a 3B/4B model in the Models tab or lower Context in Engine.\nLogs: $tail"
                    } else {
                        "Model returned 0 tokens. Tap Run again, turn off 'Enable Thinking' in Engine, or switch to a 3B/4B model."
                    }
                    return@withContext GenerationResult(
                        ok = false,
                        content = "",
                        finishReason = finishReason,
                        error = errText
                    )
                }

                val elapsedSec = ((System.currentTimeMillis() - (if (firstTokenAt > 0L) firstTokenAt else startedAt)).coerceAtLeast(1L)) / 1000.0
                val finalTps = if (reportedTps > 0.0) reportedTps else (tokenCount / elapsedSec)
                GenerationResult(
                    ok = true,
                    content = contentSb.toString(),
                    reasoning = reasoningSb.toString(),
                    nativeToolCalls = parsedNativeCalls,
                    tokensPerSecond = finalTps,
                    totalTokens = tokenCount,
                    finishReason = finishReason,
                    wasStoppedByUser = userStoppedGeneration
                )
            } catch (t: Throwable) {
                val parsedNativeCalls = parseNativeToolBuilders(nativeToolBuilders)
                val killReason = killedByFailSafeReason
                if (killReason != null) {
                    GenerationResult(
                        ok = false,
                        content = contentSb.toString(),
                        reasoning = reasoningSb.toString(),
                        nativeToolCalls = parsedNativeCalls,
                        finishReason = finishReason,
                        error = killReason
                    )
                } else if (userStoppedGeneration) {
                    GenerationResult(
                        ok = true,
                        content = contentSb.toString(),
                        reasoning = reasoningSb.toString(),
                        nativeToolCalls = parsedNativeCalls,
                        tokensPerSecond = reportedTps,
                        totalTokens = tokenCount,
                        finishReason = finishReason,
                        wasStoppedByUser = true
                    )
                } else {
                    GenerationResult(
                        ok = false,
                        content = contentSb.toString(),
                        reasoning = reasoningSb.toString(),
                        nativeToolCalls = parsedNativeCalls,
                        finishReason = finishReason,
                        error = t.message ?: t.javaClass.simpleName
                    )
                }
            } finally {
                activeCall = null
                lastActivityMs = System.currentTimeMillis()
            }
        }
    }

    private fun parseNativeToolBuilders(
        builders: Map<Int, Pair<StringBuilder, StringBuilder>>
    ): List<ParsedToolCall> {
        val result = mutableListOf<ParsedToolCall>()
        for ((_, pair) in builders) {
            val name = pair.first.toString().trim()
            if (name.isBlank()) continue
            val rawArgs = pair.second.toString().trim().ifBlank { "{}" }
            val args = runCatching { JSONObject(rawArgs) }.getOrNull()
                ?: runCatching { JSONObject(ToolProtocol.repairUnescapedNewlines(rawArgs)) }.getOrNull()
                ?: JSONObject()
            result.add(ParsedToolCall(name = name, arguments = args))
        }
        return result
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
        return stripThinkBlocks(res.content).ifBlank { res.reasoning.trim() }.trim()
    }

    fun stripThinkBlocks(raw: String): String {
        return raw
            .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<thought>[\\s\\S]*?</thought>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<\\|thought\\|>[\\s\\S]*?<\\|/thought\\|>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<\\|channel>thought[\\s\\S]*?<channel\\|>", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    fun stripOpenOrClosedThinkBlocks(raw: String): String {
        var s = stripThinkBlocks(raw)
        val openPatterns = listOf("<think>", "<thought>", "<|thought|>", "<|channel>thought")
        for (tag in openPatterns) {
            val idx = s.indexOf(tag, ignoreCase = true)
            if (idx >= 0) {
                s = s.substring(0, idx)
            }
        }
        return s.trim()
    }

    suspend fun release(context: Context? = null) = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            stopServerLocked(context?.applicationContext)
        }
    }

    private fun stopServerLocked(appCtx: Context?) {
        val prevKillReason = killedByFailSafeReason
        stopGeneration()
        killedByFailSafeReason = prevKillReason
        val wd = watchdogThread
        watchdogThread = null
        runCatching { wd?.interrupt() }

        val proc = serverProcess
        serverProcess = null
        loadedModelPath = ""
        loadedCtxSize = 0
        loadedKvCache = ""
        loadedThreads = 0
        loadedWithVision = false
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
