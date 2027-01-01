package com.localai.app.agent

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Sandboxed helpers for reading/writing user phone files (when "Allow Phone Files" is enabled)
 * and exporting outputs cleanly to Downloads/LocalAI (works with zero permissions on Android 10+).
 */
object PhoneFileTools {

    fun hasAllFilesAccess(context: Context? = null): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else if (context != null) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            false
        }
    }

    private fun resolveExternalSafe(relPath: String): File {
        val root = Environment.getExternalStorageDirectory().canonicalFile
        val clean = relPath.trim()
            .removePrefix("/storage/emulated/0")
            .removePrefix("/sdcard")
            .removePrefix("/")
            .replace("\\", "/")
        require(!clean.contains("..")) { "Parent traversal ('..') is not allowed: $relPath" }
        val target = if (clean.isBlank() || clean == ".") root else File(root, clean).canonicalFile
        val rootPrefix = root.path.trimEnd(File.separatorChar) + File.separatorChar
        require(target.path == root.path || target.path.startsWith(rootPrefix)) {
            "Path escapes external storage root: $relPath"
        }
        return target
    }

    fun listPhoneFiles(context: Context, subPath: String = "Download"): String {
        if (!hasAllFilesAccess(context)) {
            return "Phone file access not granted yet. Open the side Access drawer and tap 'Grant All-Files Access' to let the AI browse phone folders."
        }
        val dir = resolveExternalSafe(subPath.ifBlank { "Download" })
        if (!dir.exists() || !dir.isDirectory) {
            return "Directory not found: $subPath"
        }
        val entries = dir.listFiles()
            ?.sortedWith(compareBy<File>({ !it.isDirectory }, { -it.lastModified() }))
            ?.take(100)
            .orEmpty()
        if (entries.isEmpty()) return "Directory '$subPath' is empty."

        val root = Environment.getExternalStorageDirectory().canonicalFile
        return buildString {
            appendLine("Listing phone folder: $subPath (${entries.size} shown)")
            for (f in entries) {
                val rel = f.canonicalFile.relativeTo(root).path.replace("\\", "/")
                if (f.isDirectory) {
                    appendLine("[DIR]  $rel/")
                } else {
                    appendLine("[FILE] $rel (${f.length()} B)")
                }
            }
        }.trim()
    }

    fun readPhoneFile(context: Context, relPath: String, maxChars: Int = 16000): String {
        if (!hasAllFilesAccess(context)) {
            return "Phone file access not granted yet. Open the side Access drawer and tap 'Grant All-Files Access'."
        }
        val file = resolveExternalSafe(relPath)
        if (!file.exists() || !file.isFile) {
            return "File not found: $relPath"
        }
        val ext = file.extension.lowercase()
        val isImage = ext in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic")
        if (isImage) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            return "Image file: $relPath\nSize: ${file.length()} bytes\nDimensions: ${opts.outWidth}x${opts.outHeight}\nType: $ext\nTip: Use the '+' button in chat to attach this picture so a Vision model can inspect it."
        }

        if (file.length() > 2 * 1024 * 1024) {
            return "File $relPath is too large (${file.length()} bytes) to read directly as text (limit 2 MB)."
        }

        val sample = file.inputStream().use { inp ->
            val buf = ByteArray(minOf(file.length().toInt(), 4096))
            val n = inp.read(buf)
            if (n > 0) buf.copyOf(n) else ByteArray(0)
        }
        if (sample.any { it.toInt() == 0 }) {
            return "Binary file: $relPath\nSize: ${file.length()} bytes\nExtension: .$ext (not plain text)"
        }

        val text = file.readText(Charsets.UTF_8)
        val lines = text.lines()
        return buildString {
            for ((idx, line) in lines.withIndex()) {
                append("${idx + 1}: $line\n")
                if (length >= maxChars) {
                    append("... [truncated after $maxChars chars; total ${lines.size} lines]")
                    break
                }
            }
        }.trimEnd()
    }

    fun writePhoneFile(context: Context, relPath: String, content: String): Pair<String, File?> {
        val bytes = content.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 5 * 1024 * 1024) { "File exceeds 5 MB safety limit." }

        val cleanPath = relPath.trim().removePrefix("/").replace("\\", "/")
        val fileName = cleanPath.substringAfterLast('/').ifBlank { "localai-output.txt" }
        val mime = guessMimeType(fileName)

        return if (hasAllFilesAccess(context)) {
            val targetRel = if (cleanPath.contains("/")) cleanPath else "Download/LocalAI/$fileName"
            val target = resolveExternalSafe(targetRel)
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
            "Saved phone file: $targetRel (${bytes.size} bytes)" to target
        } else {
            val savedPath = exportToDownloads(context, fileName, bytes, mime)
            "Saved to $savedPath (${bytes.size} bytes)" to null
        }
    }

    fun exportToDownloads(
        context: Context,
        fileName: String,
        bytes: ByteArray,
        mimeType: String = guessMimeType(fileName)
    ): String {
        val safeName = fileName.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "localai-output-${System.currentTimeMillis()}.txt" }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LocalAI")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Could not create file in Downloads/LocalAI")
            resolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: throw IOException("Could not write to Downloads/LocalAI/$safeName")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "Downloads/LocalAI/$safeName"
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LocalAI")
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, safeName)
            FileOutputStream(outFile).use { it.write(bytes) }
            "Downloads/LocalAI/$safeName"
        }
    }

    fun guessMimeType(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase()) {
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js", "mjs" -> "application/javascript"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "csv" -> "text/csv"
            "md" -> "text/markdown"
            "txt", "log", "py", "kt", "java", "ts", "tsx", "jsx", "c", "cpp", "h", "sh", "yaml", "yml", "ini", "toml", "sql" -> "text/plain"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }
}
