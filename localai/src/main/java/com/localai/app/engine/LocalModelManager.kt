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
    TIER_8B("8B / 9B • FAST & COOLEST", "Uses ~5.5–6.5 GB RAM • Fastest, coolest vibe coding & voice (~12–20 tok/s)"),
    TIER_12B("12B • BALANCED", "Uses ~8–9 GB RAM • Rich reasoning, coding & natural voice"),
    TIER_14B("14B • MAX 16GB RAM", "Uses ~9.5–11 GB RAM • Max dense ceiling for 16 GB RAM (close background apps)")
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
    val supportsThinkingToggle: Boolean = true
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
        // === 8B / 9B TIER (Fastest & Coolest Daily Driver) ===
        LocalModelSpec(
            id = "qwen3-8b-abliterated-q4km",
            tier = ModelTier.TIER_8B,
            title = "Qwen3 8B Abliterated (Q4_K_M)",
            subtitle = "mlabonne/bartowski • Uncensored vibe coding, tool calling & fast voice",
            fileName = "mlabonne_Qwen3-8B-abliterated-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/bartowski/mlabonne_Qwen3-8B-abliterated-GGUF/resolve/main/mlabonne_Qwen3-8B-abliterated-Q4_K_M.gguf",
            expectedBytes = 5_027_784_288L,
            approxSizeLabel = "4.68 GiB",
            recommendedCtxSize = 8192,
            recommendedKvCache = "q8_0",
            supportsThinkingToggle = true
        ),
        LocalModelSpec(
            id = "qwen35-9b-abliterated-q4km",
            tier = ModelTier.TIER_8B,
            title = "Qwen3.5 9B Abliterated (Q4_K_M)",
            subtitle = "huihui-ai/mradermacher • Newer Qwen3.5 hybrid architecture, strong coder",
            fileName = "Huihui-Qwen3.5-9B-abliterated.Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/mradermacher/Huihui-Qwen3.5-9B-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-9B-abliterated.Q4_K_M.gguf",
            expectedBytes = 5_627_045_248L,
            approxSizeLabel = "5.24 GiB",
            recommendedCtxSize = 8192,
            recommendedKvCache = "q8_0",
            supportsThinkingToggle = true
        ),

        // === 12B TIER (Balanced Heavyweight) ===
        LocalModelSpec(
            id = "gemma4-12b-abliterated-q4km",
            tier = ModelTier.TIER_12B,
            title = "Gemma 4 12B IT Abliterated (Q4_K_M)",
            subtitle = "huihui-ai/mradermacher • Fully abliterated Gemma 4 12B (thinking + chat)",
            fileName = "Huihui-gemma-4-12B-it-abliterated.Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/mradermacher/Huihui-gemma-4-12B-it-abliterated-GGUF/resolve/main/Huihui-gemma-4-12B-it-abliterated.Q4_K_M.gguf",
            expectedBytes = 7_381_382_720L,
            approxSizeLabel = "6.87 GiB",
            recommendedCtxSize = 6144,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = true
        ),
        LocalModelSpec(
            id = "gemma3-12b-abliterated-q4km",
            tier = ModelTier.TIER_12B,
            title = "Gemma 3 12B IT Abliterated (Q4_K_M)",
            subtitle = "mlabonne/bartowski • Natural talking voice + strong creative & code output",
            fileName = "mlabonne_gemma-3-12b-it-abliterated-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/bartowski/mlabonne_gemma-3-12b-it-abliterated-GGUF/resolve/main/mlabonne_gemma-3-12b-it-abliterated-Q4_K_M.gguf",
            expectedBytes = 7_300_778_656L,
            approxSizeLabel = "6.80 GiB",
            recommendedCtxSize = 6144,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = false
        ),

        // === 14B TIER (Maximum Dense Parameter Ceiling for 16 GB RAM) ===
        LocalModelSpec(
            id = "qwen3-14b-abliterated-iq4xs",
            tier = ModelTier.TIER_14B,
            title = "Qwen3 14B Abliterated (IQ4_XS • 16GB Safe)",
            subtitle = "mlabonne/bartowski • Safest 14B for Pixel 16 GB RAM (leaves OS headroom)",
            fileName = "mlabonne_Qwen3-14B-abliterated-IQ4_XS.gguf",
            downloadUrl = "https://huggingface.co/bartowski/mlabonne_Qwen3-14B-abliterated-GGUF/resolve/main/mlabonne_Qwen3-14B-abliterated-IQ4_XS.gguf",
            expectedBytes = 8_110_730_336L,
            approxSizeLabel = "7.55 GiB",
            recommendedCtxSize = 4096,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = true
        ),
        LocalModelSpec(
            id = "qwen3-14b-abliterated-q4km",
            tier = ModelTier.TIER_14B,
            title = "Qwen3 14B Abliterated (Q4_K_M • Max Quality)",
            subtitle = "mlabonne/bartowski • Highest-fidelity 14B reasoning + agent (close other apps)",
            fileName = "mlabonne_Qwen3-14B-abliterated-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/bartowski/mlabonne_Qwen3-14B-abliterated-GGUF/resolve/main/mlabonne_Qwen3-14B-abliterated-Q4_K_M.gguf",
            expectedBytes = 9_001_753_696L,
            approxSizeLabel = "8.38 GiB",
            recommendedCtxSize = 4096,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = true
        ),
        LocalModelSpec(
            id = "qwen25-coder-14b-abliterated-iq4xs",
            tier = ModelTier.TIER_14B,
            title = "Qwen2.5-Coder 14B Abliterated (IQ4_XS)",
            subtitle = "bartowski • Dedicated 14B pure coding specialist, uncensored & 16GB-safe",
            fileName = "Qwen2.5-Coder-14B-Instruct-abliterated-IQ4_XS.gguf",
            downloadUrl = "https://huggingface.co/bartowski/Qwen2.5-Coder-14B-Instruct-abliterated-GGUF/resolve/main/Qwen2.5-Coder-14B-Instruct-abliterated-IQ4_XS.gguf",
            expectedBytes = 8_119_841_120L,
            approxSizeLabel = "7.56 GiB",
            recommendedCtxSize = 4096,
            recommendedKvCache = "q4_0",
            supportsThinkingToggle = false
        ),
        LocalModelSpec(
            id = "qwen25-coder-14b-abliterated-q4km",
            tier = ModelTier.TIER_14B,
            title = "Qwen2.5-Coder 14B Abliterated (Q4_K_M)",
            subtitle = "bartowski • Max-precision 14B pure coder (uses Q4_0 KV cache on 16GB RAM)",
            fileName = "Qwen2.5-Coder-14B-Instruct-abliterated-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/bartowski/Qwen2.5-Coder-14B-Instruct-abliterated-GGUF/resolve/main/Qwen2.5-Coder-14B-Instruct-abliterated-Q4_K_M.gguf",
            expectedBytes = 8_988_111_200L,
            approxSizeLabel = "8.37 GiB",
            recommendedCtxSize = 4096,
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
                    f.length() > 10_000_000L
            }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun isDownloaded(context: Context, spec: LocalModelSpec): Boolean {
        val f = File(modelsDir(context), spec.fileName)
        return f.exists() && f.length() > 50_000_000L
    }

    fun partialBytes(context: Context, spec: LocalModelSpec): Long {
        val part = File(modelsDir(context), "${spec.fileName}.part")
        return if (part.exists()) part.length() else 0L
    }

    fun deleteModel(context: Context, file: File): Boolean {
        val part = File(modelsDir(context), "${file.name}.part")
        if (part.exists()) part.delete()
        return if (file.exists()) file.delete() else false
    }

    /**
     * Downloads a GGUF file with HTTP Range resume support and strict 4 GiB OS storage
     * headroom checks before and during the download.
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
        val target = File(dir, spec.fileName)
        if (target.exists() && target.length() > 50_000_000L) {
            onProgress(DownloadProgress(target.length(), target.length(), 100, 0.0, 0L))
            return target
        }

        val part = File(dir, "${spec.fileName}.part")
        var existingBytes = if (part.exists()) part.length() else 0L

        // Pre-flight storage safety check (must leave >= 4 GiB free on phone!)
        val estRemaining = (spec.expectedBytes - existingBytes).coerceAtLeast(0L)
        val preHealth = SystemSafetyGuard.readHealth(context, dir)
        val preStorage = SystemSafetyGuard.checkCanStoreBytes(preHealth, estRemaining)
        if (!preStorage.allowed) {
            throw IOException(preStorage.reason)
        }

        val reqBuilder = Request.Builder()
            .url(spec.downloadUrl)
            .header("User-Agent", "LocalAI-Android/2.1")
            .get()
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val isPartial = resp.code == 206
            if (!resp.isSuccessful && !isPartial) {
                if (resp.code == 416 && existingBytes > 0L) {
                    part.delete()
                    existingBytes = 0L
                    return download(context, spec, isCancelled, onProgress)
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
                spec.expectedBytes > 0L -> spec.expectedBytes
                else -> 0L
            }

            // Re-verify exact remaining storage headroom once Content-Length is known
            if (totalBytes > existingBytes) {
                val exactCheck = SystemSafetyGuard.checkCanStoreBytes(
                    SystemSafetyGuard.readHealth(context, dir),
                    totalBytes - existingBytes
                )
                if (!exactCheck.allowed) {
                    throw IOException(exactCheck.reason)
                }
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

                        // Periodic storage headroom check every 100 MiB written
                        if (downloaded - lastStorageCheckAt >= 100L * 1024L * 1024L) {
                            lastStorageCheckAt = downloaded
                            val liveHealth = SystemSafetyGuard.readHealth(context, dir)
                            val rem = (totalBytes - downloaded).coerceAtLeast(0L)
                            val liveStorage = SystemSafetyGuard.checkCanStoreBytes(liveHealth, rem)
                            if (!liveStorage.allowed) {
                                throw IOException(liveStorage.reason)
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
        onProgress(DownloadProgress(target.length(), target.length(), 100, 0.0, 0L))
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
            lower.contains("14b") || lower.contains("15b") -> ModelTier.TIER_14B
            lower.contains("12b") || lower.contains("11b") -> ModelTier.TIER_12B
            else -> ModelTier.TIER_8B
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
            recommendedCtxSize = if (tier == ModelTier.TIER_14B) 4096 else 6144,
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
