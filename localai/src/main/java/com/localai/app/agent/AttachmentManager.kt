package com.localai.app.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

data class PendingAttachment(
    val id: Long = System.nanoTime(),
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val workspaceRelPath: String,
    val localFile: File,
    val isImage: Boolean,
    val extractedText: String,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val imageDataUri: String? = null
)

/**
 * Stages user-picked photos & files from Android's document/photo picker into
 * the active workspace's `attachments/` directory, extracting readable text or
 * resized JPEG base64 data URIs for vision-capable abliterated models.
 */
object AttachmentManager {

    private const val MAX_ATTACHMENT_BYTES = 15 * 1024 * 1024 // 15 MB
    private const val MAX_EXTRACTED_CHARS = 12000
    private const val MAX_IMAGE_EDGE_PX = 768

    private val TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "json", "csv", "tsv", "xml", "html", "htm", "css",
        "js", "mjs", "ts", "tsx", "jsx", "py", "kt", "kts", "java", "c", "cpp", "h",
        "hpp", "cs", "go", "rs", "rb", "php", "sh", "bat", "ps1", "sql", "yaml",
        "yml", "toml", "ini", "cfg", "conf", "log", "env", "gradle", "properties", "svg"
    )

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")

    fun stageAttachment(
        context: Context,
        workspaceManager: WorkspaceManager,
        workspaceName: String,
        uri: Uri
    ): PendingAttachment {
        val resolver = context.contentResolver
        val rawName = queryDisplayName(context, uri) ?: "attachment_${System.currentTimeMillis()}"
        val safeName = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80)
        val mimeType = resolver.getType(uri).orEmpty().ifBlank { PhoneFileTools.guessMimeType(safeName) }
        val ext = safeName.substringAfterLast('.', "").lowercase()

        val relPath = "attachments/$safeName"
        val destFile = workspaceManager.resolveSafeFile(workspaceName, relPath)
        destFile.parentFile?.mkdirs()

        val bytes = resolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_ATTACHMENT_BYTES) {
                    throw IOException("Attachment exceeds 15 MB limit: $rawName")
                }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: throw IOException("Could not open selected attachment: $rawName")

        destFile.writeBytes(bytes)

        val isImage = mimeType.startsWith("image/", ignoreCase = true) || ext in IMAGE_EXTENSIONS
        if (isImage) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val dataUri = encodeResizedImageDataUri(bytes)
            val note = buildString {
                append("[Attached image saved at $relPath")
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    append(", ${bounds.outWidth}x${bounds.outHeight}")
                }
                append(", ${bytes.size} bytes, $mimeType]")
            }
            return PendingAttachment(
                displayName = rawName,
                mimeType = mimeType,
                sizeBytes = bytes.size.toLong(),
                workspaceRelPath = relPath,
                localFile = destFile,
                isImage = true,
                extractedText = note,
                imageWidth = bounds.outWidth.coerceAtLeast(0),
                imageHeight = bounds.outHeight.coerceAtLeast(0),
                imageDataUri = dataUri
            )
        }

        val isTextLike = mimeType.startsWith("text/", ignoreCase = true) ||
            mimeType.contains("json") ||
            mimeType.contains("xml") ||
            mimeType.contains("javascript") ||
            ext in TEXT_EXTENSIONS ||
            (bytes.size <= 512 * 1024 && bytes.take(4096).none { it.toInt() == 0 })

        val extracted = if (isTextLike) {
            val fullText = String(bytes, Charsets.UTF_8)
            if (fullText.length > MAX_EXTRACTED_CHARS) {
                fullText.substring(0, MAX_EXTRACTED_CHARS) + "\n... [truncated after $MAX_EXTRACTED_CHARS chars; full file at $relPath]"
            } else {
                fullText
            }
        } else {
            "[Binary file saved to workspace at $relPath, size ${bytes.size} bytes, type $mimeType]"
        }

        return PendingAttachment(
            displayName = rawName,
            mimeType = mimeType,
            sizeBytes = bytes.size.toLong(),
            workspaceRelPath = relPath,
            localFile = destFile,
            isImage = false,
            extractedText = extracted
        )
    }

    private fun encodeResizedImageDataUri(bytes: ByteArray): String? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            while (maxDim / sampleSize > MAX_IMAGE_EDGE_PX * 2) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val rawBmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return@runCatching null

            val scale = if (maxOf(rawBmp.width, rawBmp.height) > MAX_IMAGE_EDGE_PX) {
                MAX_IMAGE_EDGE_PX.toFloat() / maxOf(rawBmp.width, rawBmp.height).toFloat()
            } else {
                1.0f
            }
            val scaled = if (scale < 1.0f) {
                val w = (rawBmp.width * scale).toInt().coerceAtLeast(1)
                val h = (rawBmp.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(rawBmp, w, h, true).also {
                    if (it !== rawBmp) rawBmp.recycle()
                }
            } else {
                rawBmp
            }

            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            scaled.recycle()
            val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            "data:image/jpeg;base64,$b64"
        }.getOrNull()
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        }.getOrNull()
    }
}
