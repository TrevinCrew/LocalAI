package com.localai.app.agent

import android.content.Context
import java.io.File

data class WorkspaceFileInfo(
    val relativePath: String,
    val sizeBytes: Long,
    val lastModified: Long
)

/**
 * Strictly sandboxed on-device workspace file manager.
 * Enforces canonical path confinement plus strict file-size and project-size quotas.
 * Zero shell execution — only bounded file operations inside app-private workspaces.
 */
class WorkspaceManager(private val workspacesRoot: File) {

    companion object {
        const val MAX_SINGLE_FILE_BYTES: Int = 2 * 1024 * 1024      // 2 MB text
        const val MAX_BINARY_FILE_BYTES: Int = 5 * 1024 * 1024      // 5 MB binary
        const val MAX_FILES_PER_WORKSPACE: Int = 100
        const val MAX_WORKSPACE_TOTAL_BYTES: Long = 25L * 1024 * 1024 // 25 MB
    }

    constructor(context: Context) : this(
        (context.getExternalFilesDir("workspaces") ?: File(context.filesDir, "workspaces")).also {
            if (!it.exists()) it.mkdirs()
        }
    )

    init {
        if (!workspacesRoot.exists()) workspacesRoot.mkdirs()
    }

    fun sanitizeWorkspaceName(name: String): String {
        val cleaned = name.trim()
            .replace(Regex("[^a-zA-Z0-9._-]"), "-")
            .replace(Regex("-+"), "-")
            .trim('-')
            .take(48)
        return cleaned.ifBlank { "my-vibe-app" }
    }

    fun listWorkspaces(): List<String> {
        val dirs = workspacesRoot.listFiles { f -> f.isDirectory }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()
        return if (dirs.isEmpty()) {
            ensureWorkspace("my-vibe-app")
            listOf("my-vibe-app")
        } else {
            dirs
        }
    }

    fun ensureWorkspace(name: String): File {
        val safe = sanitizeWorkspaceName(name)
        val dir = File(workspacesRoot, safe)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun deleteWorkspace(name: String): Boolean {
        val safe = sanitizeWorkspaceName(name)
        val dir = File(workspacesRoot, safe)
        return if (dir.exists() && dir.isDirectory) dir.deleteRecursively() else false
    }

    fun resolveSafeFile(workspaceName: String, relativePath: String): File {
        val root = ensureWorkspace(workspaceName).canonicalFile
        val cleanRel = relativePath.trim().removePrefix("/").replace("\\", "/")
        require(cleanRel.isNotBlank()) { "Path must not be blank" }
        require(!cleanRel.contains("..")) { "Parent directory traversal is not allowed: $relativePath" }
        val target = File(root, cleanRel).canonicalFile
        val rootPrefix = root.path.trimEnd(File.separatorChar) + File.separatorChar
        require(target.path == root.path || target.path.startsWith(rootPrefix)) {
            "Path escapes workspace root: $relativePath"
        }
        return target
    }

    fun listFiles(workspaceName: String, subDir: String = ""): List<WorkspaceFileInfo> {
        val root = ensureWorkspace(workspaceName).canonicalFile
        val base = if (subDir.isBlank() || subDir == ".") root else resolveSafeFile(workspaceName, subDir)
        if (!base.exists()) return emptyList()
        val results = mutableListOf<WorkspaceFileInfo>()
        base.walkTopDown()
            .maxDepth(8)
            .filter { it.isFile }
            .forEach { f ->
                val rel = f.canonicalFile.relativeTo(root).path.replace("\\", "/")
                results.add(WorkspaceFileInfo(rel, f.length(), f.lastModified()))
            }
        return results.sortedBy { it.relativePath }
    }

    fun readFile(workspaceName: String, relativePath: String, maxChars: Int = 16000): String {
        val f = resolveSafeFile(workspaceName, relativePath)
        if (!f.exists() || !f.isFile) {
            throw IllegalArgumentException("File not found: $relativePath")
        }
        val text = f.readText()
        val lines = text.lines()
        val numbered = buildString {
            for ((idx, line) in lines.withIndex()) {
                append("${idx + 1}: $line\n")
                if (length >= maxChars) {
                    append("... [truncated after $maxChars chars; total ${lines.size} lines]")
                    break
                }
            }
        }
        return numbered.trimEnd()
    }

    fun readFileRaw(workspaceName: String, relativePath: String): String {
        val f = resolveSafeFile(workspaceName, relativePath)
        if (!f.exists() || !f.isFile) return ""
        return f.readText()
    }

    fun writeFile(workspaceName: String, relativePath: String, content: String): String {
        val bytes = content.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_SINGLE_FILE_BYTES) {
            "File exceeds 2 MB safety limit (${bytes.size} bytes)"
        }
        val f = resolveSafeFile(workspaceName, relativePath)
        val existingFiles = listFiles(workspaceName)
        if (!f.exists() && existingFiles.size >= MAX_FILES_PER_WORKSPACE) {
            throw IllegalStateException("Workspace safety cap reached (max $MAX_FILES_PER_WORKSPACE files)")
        }
        val currentTotal = existingFiles.sumOf { it.sizeBytes } - (if (f.exists()) f.length() else 0L)
        require(currentTotal + bytes.size <= MAX_WORKSPACE_TOTAL_BYTES) {
            "Workspace safety cap reached (max 25 MB total)"
        }

        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        val lineCount = content.lines().size
        return "Wrote $relativePath ($lineCount lines, ${content.length} chars)"
    }

    fun writeBinaryFile(workspaceName: String, relativePath: String, bytes: ByteArray): String {
        require(bytes.size <= MAX_BINARY_FILE_BYTES) {
            "Binary file exceeds 5 MB safety limit (${bytes.size} bytes)"
        }
        val f = resolveSafeFile(workspaceName, relativePath)
        val existingFiles = listFiles(workspaceName)
        if (!f.exists() && existingFiles.size >= MAX_FILES_PER_WORKSPACE) {
            throw IllegalStateException("Workspace safety cap reached (max $MAX_FILES_PER_WORKSPACE files)")
        }
        val currentTotal = existingFiles.sumOf { it.sizeBytes } - (if (f.exists()) f.length() else 0L)
        require(currentTotal + bytes.size <= MAX_WORKSPACE_TOTAL_BYTES) {
            "Workspace safety cap reached (max 25 MB total)"
        }
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        return "Wrote binary file $relativePath (${bytes.size} bytes)"
    }

    fun resolveExistingFile(workspaceName: String, relativePath: String): File? {
        return runCatching {
            val f = resolveSafeFile(workspaceName, relativePath)
            if (f.exists() && f.isFile) f else null
        }.getOrNull()
    }

    fun patchFile(workspaceName: String, relativePath: String, find: String, replace: String): String {
        val f = resolveSafeFile(workspaceName, relativePath)
        if (!f.exists() || !f.isFile) {
            throw IllegalArgumentException("File not found: $relativePath")
        }
        val current = f.readText()
        if (!current.contains(find)) {
            throw IllegalArgumentException("Target snippet not found in $relativePath")
        }
        val updated = current.replaceFirst(find, replace)
        writeFile(workspaceName, relativePath, updated)
        return "Patched $relativePath (${updated.lines().size} lines)"
    }

    fun deleteFile(workspaceName: String, relativePath: String): String {
        val f = resolveSafeFile(workspaceName, relativePath)
        if (!f.exists()) return "File did not exist: $relativePath"
        val ok = f.delete()
        return if (ok) "Deleted $relativePath" else "Failed to delete $relativePath"
    }

    fun searchFiles(workspaceName: String, query: String): String {
        if (query.isBlank()) return "Empty search query."
        val root = ensureWorkspace(workspaceName).canonicalFile
        val hits = mutableListOf<String>()
        root.walkTopDown()
            .maxDepth(8)
            .filter { it.isFile && it.length() < 512_000L }
            .forEach { file ->
                val rel = file.canonicalFile.relativeTo(root).path.replace("\\", "/")
                runCatching {
                    file.readLines().forEachIndexed { idx, line ->
                        if (line.contains(query, ignoreCase = true)) {
                            hits.add("$rel:${idx + 1}: ${line.trim().take(160)}")
                        }
                    }
                }
            }
        return if (hits.isEmpty()) {
            "No matches for '$query'."
        } else {
            hits.take(40).joinToString("\n")
        }
    }

    fun findPreviewHtml(workspaceName: String): File? {
        val root = ensureWorkspace(workspaceName)
        val index = File(root, "index.html")
        if (index.exists() && index.isFile) return index
        return root.walkTopDown()
            .maxDepth(4)
            .firstOrNull { it.isFile && it.name.endsWith(".html", ignoreCase = true) }
    }
}
