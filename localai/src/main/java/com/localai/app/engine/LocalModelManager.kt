package com.localai.app.engine

import android.content.Context
import android.net.Uri
import com.localai.app.safety.SystemSafetyGuard
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

enum class ModelTier(val badge: String, val ramNote: String) {
    TIER_LIGHT("3B / 4B • LOW RAM (RECOMMENDED)", "Uses ~2.5–3.8 GB RAM • Fast (~20–35 tok/s) • Best for zero RAM crashes"),
    TIER_MID("7B / 8B • BALANCED RAM", "Uses ~4.8–5.8 GB RAM • Stronger coding, web search & reasoning"),
    TIER_LARGE("9B / 12B • HIGH RAM (12–16 GB)", "Uses ~6.0–7.8 GB RAM • Optional heavier models (close background apps)")
}

data class LocalModelSpec(
    val id: String,
    val tier: ModelTier,
    val title: String,
    val subtitle: String,
    val fileName: String,
    val downloadUrl: String,
    val expectedBytes: Long,
    val approxSizeLabel: String,
    val recommendedCtxSize: Int,
    val recommendedKvCache: String,
    val supportsThinkingToggle: Boolean = true,
    val mmprojFileName: String? = null,
    val mmprojDownloadUrl: String? = null,
    val mmprojExpectedBytes: Long = 0L,
    val supportsVision: Boolean = false
)

data class DownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val percent: Int,
    val speedMbps: Double,
    val etaSeconds: Long
)

object LocalModelManager {

    val CATALOG = listOf(
        // === 3B / 4B TIER (Low RAM — Recommended Daily Drivers) ===
        LocalModelSpec(
            id = "qwen35-4b-abliterated-vision-q4km",
            tier = ModelTier.TIER_LIGHT,
            title = "Huihui Qwen3.5 4B Abliterated + Vision (Q4_K_M)",
            subtitle = "huihui-ai/mradermacher • Uncensored chat, coding, tool calls & picture vision",
            fileName = "Huihui-Qwen3.5-4B-abliterated.Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/mradermacher/Huihui-Qwen3.5-4B-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-4B-abliterated.Q4_K_M.gguf",
            expectedBytes = 2_707_514_688L,
            approxSizeLabel = "2.52 GiB + 0.34 GiB Vision",
            recommendedCtxSize = 4096,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = true,
            mmprojFileName = "Huihui-Qwen3.5-4B-abliterated.mmproj-Q8_0.gguf",
            mmprojDownloadUrl = "https://huggingface.co/mradermacher/Huihui-Qwen3.5-4B-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-4B-abliterated.mmproj-Q8_0.gguf",
            mmprojExpectedBytes = 366_894_720L,
            supportsVision = true
        ),
        LocalModelSpec(
            id = "qwen3-4b-instruct-2507-abliterated-q4km",
            tier = ModelTier.TIER_LIGHT,
            title = "Qwen3 4B Instruct Abliterated (Q4_K_M)",
            subtitle = "huihui-ai/mradermacher • Direct non-thinking answers, fast tools & low RAM",
            fileName = "Huihui-Qwen3-4B-Instruct-2507-abliterated.Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/mradermacher/Huihui-Qwen3-4B-Instruct-2507-abliterated-GGUF/resolve/main/Huihui-Qwen3-4B-Instruct-2507-abliterated.Q4_K_M.gguf",
            expectedBytes = 2_497_281_312L,
            approxSizeLabel = "2.33 GiB",
            recommendedCtxSize = 4096,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = false
        ),
        LocalModelSpec(
            id = "qwen25-coder-3b-abliterated-q4km",
            tier = ModelTier.TIER_LIGHT,
            title = "Qwen2.5-Coder 3B Abliterated (Q4_K_M)",
            subtitle = "bartowski • Ultra-light coding & vibe-app builder (~2.5 GB RAM total)",
            fileName = "Qwen2.5-Coder-3B-Instruct-abliterated-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/bartowski/Qwen2.5-Coder-3B-Instruct-abliterated-GGUF/resolve/main/Qwen2.5-Coder-3B-Instruct-abliterated-Q4_K_M.gguf",
            expectedBytes = 1_929_903_488L,
            approxSizeLabel = "1.80 GiB",
            recommendedCtxSize = 4096,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = false
        ),
        LocalModelSpec(
            id = "gemma3-4b-abliterated-q4km",
            tier = ModelTier.TIER_LIGHT,
            title = "Gemma 3 4B IT Abliterated (Q4_K_M)",
            subtitle = "mlabonne • Natural voice chat, writing & fast uncensored responses",
            fileName = "gemma-3-4b-it-abliterated.q4_k_m.gguf",
            downloadUrl = "https://huggingface.co/mlabonne/gemma-3-4b-it-abliterated-GGUF/resolve/main/gemma-3-4b-it-abliterated.q4_k_m.gguf",
            expectedBytes = 2_489_894_016L,
            approxSizeLabel = "2.32 GiB",
            recommendedCtxSize = 4096,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = false
        ),

        // === 7B / 8B TIER (Balanced RAM & Capability) ===
        LocalModelSpec(
            id = "qwen25-coder-7b-abliterated-iq4xs",
            tier = ModelTier.TIER_MID,
            title = "Qwen2.5-Coder 7B Abliterated (IQ4_XS • RAM-Safe)",
            subtitle = "bartowski • Dedicated coding agent, trimmed quantization for lower RAM",
            fileName = "Qwen2.5-Coder-7B-Instruct-abliterated-IQ4_XS.gguf",
            downloadUrl = "https://huggingface.co/bartowski/Qwen2.5-Coder-7B-Instruct-abliterated-GGUF/resolve/main/Qwen2.5-Coder-7B-Instruct-abliterated-IQ4_XS.gguf",
            expectedBytes = 4_218_473_312L,
            approxSizeLabel = "3.93 GiB",
            recommendedCtxSize = 4096,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = false
        ),
        LocalModelSpec(
            id = "qwen3-8b-abliterated-iq4xs",
            tier = ModelTier.TIER_MID,
            title = "Qwen3 8B Abliterated (IQ4_XS • RAM-Safe)",
            subtitle = "mlabonne/bartowski • Strong uncensored reasoning, coding & tool calls",
            fileName = "mlabonne_Qwen3-8B-abliterated-IQ4_XS.gguf",
            downloadUrl = "https://huggingface.co/bartowski/mlabonne_Qwen3-8B-abliterated-GGUF/resolve/main/mlabonne_Qwen3-8B-abliterated-IQ4_XS.gguf",
            expectedBytes = 4_561_839_712L,
            approxSizeLabel = "4.25 GiB",
            recommendedCtxSize = 4096,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = true
        ),
        LocalModelSpec(
            id = "qwen3-8b-abliterated-q4km",
            tier = ModelTier.TIER_MID,
            title = "Qwen3 8B Abliterated (Q4_K_M)",
            subtitle = "mlabonne/bartowski • Higher precision 8B vibe coder & web researcher",
            fileName = "mlabonne_Qwen3-8B-abliterated-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/bartowski/mlabonne_Qwen3-8B-abliterated-GGUF/resolve/main/mlabonne_Qwen3-8B-abliterated-Q4_K_M.gguf",
            expectedBytes = 5_027_784_288L,
            approxSizeLabel = "4.68 GiB",
            recommendedCtxSize = 4096,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = true
        ),

        // === 9B / 12B TIER (Optional Heavier Models) ===
        LocalModelSpec(
            id = "qwen35-9b-abliterated-q4km",
            tier = ModelTier.TIER_LARGE,
            title = "Qwen3.5 9B Abliterated (Q4_K_M)",
            subtitle = "huihui-ai/mradermacher • Newer Qwen3.5 hybrid architecture (close heavy apps)",
            fileName = "Huihui-Qwen3.5-9B-abliterated.Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/mradermacher/Huihui-Qwen3.5-9B-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-9B-abliterated.Q4_K_M.gguf",
            expectedBytes = 5_627_045_248L,
            approxSizeLabel = "5.24 GiB",
            recommendedCtxSize = 3072,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = true
        ),
        LocalModelSpec(
            id = "gemma3-12b-abliterated-q4km",
            tier = ModelTier.TIER_LARGE,
            title = "Gemma 3 12B IT Abliterated (Q4_K_M)",
            subtitle = "mlabonne/bartowski • Rich natural voice & writing (12–16 GB RAM only)",
            fileName = "mlabonne_gemma-3-12b-it-abliterated-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/bartowski/mlabonne_gemma-3-12b-it-abliterated-GGUF/resolve/main/mlabonne_gemma-3-12b-it-abliterated-Q4_K_M.gguf",
            expectedBytes = 7_300_778_656L,
            approxSizeLabel = "6.80 GiB",
            recommendedCtxSize = 3072,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = false
        )
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun modelsDir(context: Context): File {
        val base = context.getExternalFilesDir("models") ?: File(context.filesDir, "models")
        if (!base.exists()) base.mkdirs()
        return base
    }

    fun listDownloadedModels(context: Context): List<File> {
        return modelsDir(context)
            .listFiles { f ->
                f.isFile &&
                    f.name.endsWith(".gguf", ignoreCase = true) &&
                    !f.name.contains("mmproj", ignoreCase = true) &&
                    f.length() > 10_000_000L
            }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun findMmprojForModel(modelFile: File): File? {
        val dir = modelFile.parentFile ?: return null
        if (!dir.exists()) return null

        val spec = CATALOG.firstOrNull { it.fileName.equals(modelFile.name, ignoreCase = true) }
        if (spec?.mmprojFileName != null) {
            val exact = File(dir, spec.mmprojFileName)
            if (exact.exists() && exact.length() > 5_000_000L) return exact
        }

        val stem = modelFile.nameWithoutExtension
            .substringBefore(".Q")
            .substringBefore(".IQ")
            .substringBefore("-Q")
            .substringBefore("-IQ")
        if (stem.length >= 6) {
            val sibling = dir.listFiles { f ->
                f.isFile &&
                    f.name.endsWith(".gguf", ignoreCase = true) &&
                    f.name.contains("mmproj", ignoreCase = true) &&
                    f.name.startsWith(stem, ignoreCase = true) &&
                    f.length() > 5_000_000L
            }?.firstOrNull()
            if (sibling != null) return sibling
        }
        return null
    }

    fun isDownloaded(context: Context, spec: LocalModelSpec): Boolean {
        val f = File(modelsDir(context), spec.fileName)
        return f.exists() && f.length() > 50_000_000L
    }

    fun partialBytes(context: Context, spec: LocalModelSpec): Long {
        val part = File(modelsDir(context), "${spec.fileName}.part")
        return if (part.exists()) part.length() else 0L
    }

    fun clearPartialDownload(context: Context, spec: LocalModelSpec): Boolean {
        val part = File(modelsDir(context), "${spec.fileName}.part")
        val mmPart = spec.mmprojFileName?.let { File(modelsDir(context), "$it.part") }
        val d1 = if (part.exists()) part.delete() else false
        val d2 = if (mmPart != null && mmPart.exists()) mmPart.delete() else false
        return d1 || d2
    }

    fun deleteModel(context: Context, file: File): Boolean {
        val dir = modelsDir(context)
        val part = File(dir, "${file.name}.part")
        if (part.exists()) part.delete()

        val spec = CATALOG.firstOrNull { it.fileName.equals(file.name, ignoreCase = true) }
        if (spec?.mmprojFileName != null) {
            val otherUsing = CATALOG.any {
                it.id != spec.id &&
                    it.mmprojFileName == spec.mmprojFileName &&
                    File(dir, it.fileName).exists()
            }
            if (!otherUsing) {
                val mmFile = File(dir, spec.mmprojFileName)
                if (mmFile.exists()) mmFile.delete()
                val mmPart = File(dir, "${spec.mmprojFileName}.part")
                if (mmPart.exists()) mmPart.delete()
            }
        }
        return if (file.exists()) file.delete() else false
    }

    /**
     * Downloads a GGUF file (plus optional companion mmproj vision projector)
     * with HTTP Range resume support and a 1.5 GiB OS storage headroom guard.
     */
    fun download(
        context: Context,
        spec: LocalModelSpec,
        isCancelled: () -> Boolean,
        onProgress: (DownloadProgress) -> Unit
    ): File {
        if (!spec.downloadUrl.startsWith("https://", ignoreCase = true)) {
            throw IOException("Safety guard: only HTTPS model download URLs are permitted.")
        }

        val dir = modelsDir(context)
        val target = downloadSingleFile(
            context = context,
            dir = dir,
            url = spec.downloadUrl,
            fileName = spec.fileName,
            expectedBytes = spec.expectedBytes,
            isCancelled = isCancelled,
            onProgress = onProgress
        )

        val mmUrl = spec.mmprojDownloadUrl
        val mmName = spec.mmprojFileName
        if (!mmUrl.isNullOrBlank() && !mmName.isNullOrBlank() && !isCancelled()) {
            val mmTarget = File(dir, mmName)
            if (!mmTarget.exists() || mmTarget.length() <= 5_000_000L) {
                runCatching {
                    downloadSingleFile(
                        context = context,
                        dir = dir,
                        url = mmUrl,
                        fileName = mmName,
                        expectedBytes = spec.mmprojExpectedBytes,
                        isCancelled = isCancelled,
                        onProgress = { p ->
                            onProgress(p.copy(percent = p.percent.coerceIn(0, 99)))
                        }
                    )
                }
            }
        }

        onProgress(DownloadProgress(target.length(), target.length(), 100, 0.0, 0L))
        return target
    }

    private fun downloadSingleFile(
        context: Context,
        dir: File,
        url: String,
        fileName: String,
        expectedBytes: Long,
        isCancelled: () -> Boolean,
        onProgress: (DownloadProgress) -> Unit
    ): File {
        val target = File(dir, fileName)
        if (target.exists() && target.length() > 5_000_000L) {
            onProgress(DownloadProgress(target.length(), target.length(), 100, 0.0, 0L))
            return target
        }

        val part = File(dir, "$fileName.part")
        var existingBytes = if (part.exists()) part.length() else 0L

        val estRemaining = (expectedBytes - existingBytes).coerceAtLeast(0L)
        val preHealth = SystemSafetyGuard.readHealth(context, dir)
        val preStorage = SystemSafetyGuard.checkCanStoreBytes(preHealth, estRemaining)
        if (!preStorage.allowed) {
            throw IOException(preStorage.reason)
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "LocalAI-Android/2.2.0")
            .get()
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val isPartial = resp.code == 206
            if (!resp.isSuccessful && !isPartial) {
                if (resp.code == 416 && existingBytes > 0L) {
                    part.delete()
                    return downloadSingleFile(context, dir, url, fileName, expectedBytes, isCancelled, onProgress)
                }
                throw IOException("Download failed: HTTP ${resp.code}")
            }

            if (!isPartial && existingBytes > 0L) {
                part.delete()
                existingBytes = 0L
            }

            val body = resp.body ?: throw IOException("Empty response body")
            val contentLength = body.contentLength()
            val totalBytes = when {
                isPartial && contentLength > 0L -> existingBytes + contentLength
                contentLength > 0L -> contentLength
                expectedBytes > 0L -> expectedBytes
                else -> 0L
            }

            val startedAt = System.currentTimeMillis()
            val startBytes = existingBytes
            var downloaded = existingBytes
            var lastReport = 0L
            var lastStorageCheckAt = downloaded

            body.byteStream().use { input ->
                RandomAccessFile(part, "rw").use { raf ->
                    raf.seek(existingBytes)
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        if (isCancelled()) {
                            throw IOException("Download paused (partial file saved for resume)")
                        }
                        val read = input.read(buf)
                        if (read == -1) break
                        raf.write(buf, 0, read)
                        downloaded += read

                        if (downloaded - lastStorageCheckAt >= 200L * 1024L * 1024L) {
                            lastStorageCheckAt = downloaded
                            val liveHealth = SystemSafetyGuard.readHealth(context, dir)
                            val liveStorage = SystemSafetyGuard.checkCanStoreBytes(liveHealth, 0L)
                            if (!liveStorage.allowed) {
                                throw IOException("Paused download: free disk dropped below 1.5 GB OS safety buffer.")
                            }
                        }

                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 300L) {
                            lastReport = now
                            val elapsedSec = ((now - startedAt).coerceAtLeast(1L)) / 1000.0
                            val deltaBytes = (downloaded - startBytes).coerceAtLeast(0L)
                            val bytesPerSec = deltaBytes / elapsedSec
                            val mbPerSec = bytesPerSec / (1024.0 * 1024.0)
                            val remainingBytes = (totalBytes - downloaded).coerceAtLeast(0L)
                            val etaSec = if (bytesPerSec > 1024.0 && totalBytes > 0L) {
                                (remainingBytes / bytesPerSec).toLong()
                            } else 0L
                            val pct = if (totalBytes > 0L) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else 0
                            onProgress(DownloadProgress(downloaded, totalBytes, pct, mbPerSec, etaSec))
                        }
                    }
                    raf.fd.sync()
                }
            }
        }

        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        return target
    }

    fun buildCustomSpec(url: String): LocalModelSpec {
        val cleanUrl = url.trim()
        require(cleanUrl.startsWith("https://", ignoreCase = true)) {
            "Only HTTPS URLs are allowed for safety."
        }
        val rawName = cleanUrl.substringAfterLast('/').substringBefore('?').ifBlank { "custom-model.gguf" }
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val fileName = if (rawName.endsWith(".gguf", ignoreCase = true)) rawName else "$rawName.gguf"
        val lower = fileName.lowercase()
        val tier = when {
            lower.contains("14b") || lower.contains("15b") || lower.contains("12b") || lower.contains("11b") || lower.contains("9b") -> ModelTier.TIER_LARGE
            lower.contains("7b") || lower.contains("8b") -> ModelTier.TIER_MID
            else -> ModelTier.TIER_LIGHT
        }
        return LocalModelSpec(
            id = "custom-${fileName.hashCode()}",
            tier = tier,
            title = fileName.removeSuffix(".gguf"),
            subtitle = "Custom GGUF URL",
            fileName = fileName,
            downloadUrl = cleanUrl,
            expectedBytes = 0L,
            approxSizeLabel = "Custom",
            recommendedCtxSize = if (tier == ModelTier.TIER_LARGE) 3072 else 4096,
            recommendedKvCache = "q4_0"
        )
    }

    fun importFromUri(context: Context, uri: Uri, suggestedName: String): File {
        val dir = modelsDir(context)
        val storageCheck = SystemSafetyGuard.checkCanStoreBytes(
            SystemSafetyGuard.readHealth(context, dir),
            512L * 1024L * 1024L
        )
        if (!storageCheck.allowed) {
            throw IOException(storageCheck.reason)
        }
        val safeName = suggestedName.ifBlank { "custom_model.gguf" }
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .let { if (it.endsWith(".gguf", ignoreCase = true)) it else "$it.gguf" }
        val target = File(dir, safeName)
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(target).use { output ->
                input.copyTo(output, bufferSize = 128 * 1024)
            }
        } ?: throw IOException("Could not open selected file")
        return target
    }

    fun formatBytes(bytes: Long): String {
        val gib = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gib >= 1.0) {
            String.format("%.2f GiB", gib)
        } else {
            val mib = bytes / (1024.0 * 1024.0)
            String.format("%.0f MiB", mib)
        }
    }
}
