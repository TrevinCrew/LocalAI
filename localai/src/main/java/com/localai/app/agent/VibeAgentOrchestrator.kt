package com.localai.app.agent

import android.content.Context
import android.util.Base64
import com.localai.app.engine.AgentMode
import com.localai.app.engine.ChatMessageDto
import com.localai.app.engine.LocalAiConfig
import com.localai.app.engine.LocalInferenceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

enum class TimelineRole {
    USER,
    ASSISTANT,
    TOOL,
    SYSTEM
}

data class TimelineEntry(
    val id: Long = System.nanoTime(),
    val role: TimelineRole,
    val title: String,
    val body: String,
    val reasoning: String = "",
    val meta: String = "",
    val hasPreviewAction: Boolean = false,
    val outputFilePath: String? = null,
    val outputFileName: String? = null,
    val openBrowserUrl: String? = null
)

interface AgentListener {
    fun onStatus(status: String)
    fun onAssistantDraftStarted(entryId: Long)
    fun onAssistantDraftUpdated(entryId: Long, visibleText: String, reasoningText: String, tokensPerSec: Double)
    fun onAssistantDraftFinished(entryId: Long, finalText: String, reasoningText: String, meta: String, showPreview: Boolean)
    fun onToolExecuted(entry: TimelineEntry)
    fun onWorkspaceChanged()
    fun onSpeakSentence(sentence: String)
    fun onOpenBrowserUrl(url: String)
}

/**
 * Autonomous on-device vibe-coding, web-research, file-output, and talking agent orchestrator.
 * Respects user-controlled permission checkboxes (Internet & Browser, Phone Files, Attachments)
 * and guarantees visible output on every turn (never silently displays a blank "(Done)").
 */
class VibeAgentOrchestrator(
    private val context: Context,
    private val workspaceManager: WorkspaceManager
) {
    private val conversationHistory = mutableListOf<ChatMessageDto>()

    @Volatile
    private var cancelled: Boolean = false

    fun clearHistory() {
        conversationHistory.clear()
    }

    fun stop() {
        cancelled = true
        LocalInferenceEngine.stopGeneration()
    }

    suspend fun runUserTurn(
        config: LocalAiConfig,
        userText: String,
        attachments: List<PendingAttachment> = emptyList(),
        listener: AgentListener
    ) = withContext(Dispatchers.IO) {
        cancelled = false

        val activeAttachments = if (config.allowAttachments) attachments else emptyList()
        val combinedUserPrompt = buildPromptWithAttachments(userText, activeAttachments)
        val imageDataUris = activeAttachments.mapNotNull { if (it.isImage) it.imageDataUri else null }

        conversationHistory.add(
            ChatMessageDto(
                role = "user",
                content = combinedUserPrompt,
                imageDataUris = imageDataUris
            )
        )

        while (conversationHistory.size > 16) {
            conversationHistory.removeAt(0)
        }

        val maxSteps = when {
            config.agentMode == AgentMode.VIBE_AGENT -> 6
            config.agentMode == AgentMode.DIRECT_CHAT -> 6
            config.agentMode == AgentMode.VOICE_TALK && config.allowInternet -> 3
            else -> 1
        }

        var previewTriggered = false
        val createdFilesInTurn = mutableListOf<String>()
        var executedAnyToolInTurn = false
        var lastStepEndedWithTools = false

        for (step in 1..maxSteps) {
            if (cancelled) break

            val files = workspaceManager.listFiles(config.activeWorkspace)
            val summary = files.take(40).joinToString("\n") {
                "- ${it.relativePath} (${it.sizeBytes} B)"
            }
            val systemPrompt = ToolProtocol.buildAgentSystemPrompt(
                baseSystemPrompt = config.systemPrompt,
                mode = config.agentMode,
                workspaceName = config.activeWorkspace,
                fileSummary = summary,
                allowInternet = config.allowInternet,
                allowPhoneFiles = config.allowPhoneFiles,
                allowAttachments = config.allowAttachments
            )

            val messages = mutableListOf(ChatMessageDto("system", systemPrompt))
            messages.addAll(conversationHistory)

            val draftId = System.nanoTime()
            listener.onAssistantDraftStarted(draftId)

            val spokenCursor = StringBuilder()
            var spokenIndex = 0
            val shouldSpeakStream = (config.autoSpeakReplies || config.agentMode == AgentMode.VOICE_TALK)

            val rawContentAcc = StringBuilder()
            val rawReasoningAcc = StringBuilder()

            val result = LocalInferenceEngine.streamChatCompletion(
                context = context,
                config = config,
                messages = messages,
                temperature = config.temperature.toDouble(),
                maxTokens = config.maxTokens,
                enableThinking = config.enableThinking && config.agentMode != AgentMode.VOICE_TALK,
                onStatus = { listener.onStatus(it) }
            ) { cDelta, rDelta, tps ->
                if (cDelta.isNotEmpty()) rawContentAcc.append(cDelta)
                if (rDelta.isNotEmpty()) rawReasoningAcc.append(rDelta)

                val fullRaw = rawContentAcc.toString()
                val visible = LocalInferenceEngine.stripOpenOrClosedThinkBlocks(fullRaw)
                val inlineThink = extractInlineThink(fullRaw)
                val combinedReasoning = buildString {
                    if (rawReasoningAcc.isNotEmpty()) append(rawReasoningAcc)
                    if (inlineThink.isNotEmpty()) {
                        if (isNotEmpty()) append("\n")
                        append(inlineThink)
                    }
                }

                listener.onAssistantDraftUpdated(draftId, visible, combinedReasoning, tps)

                if (shouldSpeakStream && !visible.contains("<tool_call", ignoreCase = true)) {
                    spokenCursor.clear()
                    spokenCursor.append(cleanForSpeech(visible))
                    val pending = spokenCursor.substring(spokenIndex.coerceAtMost(spokenCursor.length))
                    val sentenceEnd = findSentenceBoundary(pending)
                    if (sentenceEnd > 0) {
                        val toSpeak = pending.substring(0, sentenceEnd).trim()
                        spokenIndex += sentenceEnd
                        if (toSpeak.length >= 2) {
                            listener.onSpeakSentence(toSpeak)
                        }
                    }
                }
            }

            if (!result.ok) {
                listener.onAssistantDraftFinished(
                    entryId = draftId,
                    finalText = "[Safety / Engine Notice] ${result.error ?: "Unknown error"}",
                    reasoningText = "",
                    meta = "Stopped",
                    showPreview = false
                )
                return@withContext
            }

            val strippedContent = LocalInferenceEngine.stripThinkBlocks(result.content)
            val combinedReasoning = buildString {
                if (result.reasoning.isNotBlank()) append(result.reasoning.trim())
                val inline = extractInlineThink(result.content)
                if (inline.isNotBlank()) {
                    if (isNotEmpty()) append("\n")
                    append(inline)
                }
            }

            val toolCalls = collectMergedToolCalls(
                nativeCalls = result.nativeToolCalls,
                strippedContent = strippedContent,
                reasoning = combinedReasoning
            )

            val displayProse = if (toolCalls.isNotEmpty()) {
                ToolProtocol.stripToolCalls(strippedContent)
            } else {
                strippedContent
            }

            val speedMeta = String.format(
                "%.1f tok/s • %d tok • %s",
                result.tokensPerSecond,
                result.totalTokens,
                LocalInferenceEngine.currentModelName().substringBeforeLast('.')
            )

            if (toolCalls.isEmpty()) {
                lastStepEndedWithTools = false
                val finalText = when {
                    displayProse.isNotBlank() -> displayProse
                    result.wasStoppedByUser -> "(Generation stopped by user)"
                    combinedReasoning.isNotBlank() -> combinedReasoning
                    result.content.isNotBlank() -> result.content.trim()
                    createdFilesInTurn.isNotEmpty() ->
                        "Done! Created/updated files:\n" + createdFilesInTurn.joinToString("\n") { "• $it" }
                    else ->
                        "[Notice] Model finished with no visible text (${result.totalTokens} tokens). " +
                            "Try turning off 'Enable Thinking' in the Engine tab or switching to a 3B/4B model."
                }

                conversationHistory.add(ChatMessageDto("assistant", finalText))
                val hasHtml = workspaceManager.findPreviewHtml(config.activeWorkspace) != null
                listener.onAssistantDraftFinished(
                    entryId = draftId,
                    finalText = finalText,
                    reasoningText = if (finalText == combinedReasoning) "" else combinedReasoning,
                    meta = speedMeta,
                    showPreview = previewTriggered || (config.agentMode == AgentMode.VIBE_AGENT && hasHtml)
                )

                if (shouldSpeakStream && finalText.isNotBlank()) {
                    val cleanAll = cleanForSpeech(finalText)
                    if (spokenIndex < cleanAll.length) {
                        val rem = cleanAll.substring(spokenIndex).trim()
                        if (rem.isNotEmpty()) listener.onSpeakSentence(rem)
                    }
                }
                return@withContext
            }

            executedAnyToolInTurn = true
            lastStepEndedWithTools = true
            conversationHistory.add(ChatMessageDto("assistant", strippedContent.ifBlank { combinedReasoning }))
            listener.onAssistantDraftFinished(
                entryId = draftId,
                finalText = displayProse.ifBlank { "Running ${toolCalls.size} tool(s): ${toolCalls.joinToString(", ") { it.name }}..." },
                reasoningText = combinedReasoning,
                meta = "$speedMeta • step $step/$maxSteps",
                showPreview = false
            )

            val toolResultsBuilder = StringBuilder()
            for (call in toolCalls.take(8)) {
                if (cancelled) break
                val outcome = executeTool(config, call)

                if (outcome.modifiedWorkspace) listener.onWorkspaceChanged()
                if (outcome.triggeredPreview) previewTriggered = true
                if (outcome.outputFilePath != null) {
                    createdFilesInTurn.add(outcome.outputFileName ?: File(outcome.outputFilePath).name)
                }
                if (outcome.openBrowserUrl != null) {
                    listener.onOpenBrowserUrl(outcome.openBrowserUrl)
                }

                listener.onToolExecuted(
                    TimelineEntry(
                        role = TimelineRole.TOOL,
                        title = outcome.title,
                        body = outcome.output.take(1600),
                        meta = outcome.meta,
                        hasPreviewAction = outcome.triggeredPreview,
                        outputFilePath = outcome.outputFilePath,
                        outputFileName = outcome.outputFileName,
                        openBrowserUrl = outcome.openBrowserUrl
                    )
                )

                toolResultsBuilder.appendLine("<tool_result name=\"${call.name}\">")
                toolResultsBuilder.appendLine(outcome.output.take(5000))
                toolResultsBuilder.appendLine("</tool_result>")
            }

            conversationHistory.add(
                ChatMessageDto(
                    role = "user",
                    content = "Tool execution results:\n$toolResultsBuilder\nNow write a clear, helpful response summarizing what you found or created for the user."
                )
            )
        }

        if (lastStepEndedWithTools && executedAnyToolInTurn && !cancelled) {
            val summaryBody = if (createdFilesInTurn.isNotEmpty()) {
                "Finished tool steps! Created/updated files:\n" +
                    createdFilesInTurn.distinct().joinToString("\n") { "• $it" }
            } else {
                "Finished tool steps. Tap View / Save / Copy on any result card above."
            }
            listener.onToolExecuted(
                TimelineEntry(
                    role = TimelineRole.ASSISTANT,
                    title = "LocalAI Summary",
                    body = summaryBody,
                    meta = "Completed",
                    hasPreviewAction = previewTriggered
                )
            )
        }
    }

    private fun buildPromptWithAttachments(userText: String, attachments: List<PendingAttachment>): String {
        if (attachments.isEmpty()) return userText
        return buildString {
            appendLine(userText.trim())
            appendLine()
            appendLine("ATTACHED FILES FROM USER:")
            for (att in attachments) {
                appendLine("--- ${att.displayName} (saved at workspace path: ${att.workspaceRelPath}, ${att.sizeBytes} bytes, ${att.mimeType}) ---")
                appendLine(att.extractedText)
                appendLine("--- end ${att.displayName} ---")
            }
        }.trim()
    }

    private fun collectMergedToolCalls(
        nativeCalls: List<ParsedToolCall>,
        strippedContent: String,
        reasoning: String
    ): List<ParsedToolCall> {
        val merged = mutableListOf<ParsedToolCall>()
        val seen = mutableSetOf<String>()

        fun addUnique(call: ParsedToolCall) {
            val key = "${call.name}|${call.arguments}"
            if (seen.add(key)) merged.add(call)
        }

        nativeCalls.forEach(::addUnique)
        ToolProtocol.parseToolCalls(strippedContent).forEach(::addUnique)
        if (merged.isEmpty() && reasoning.isNotBlank()) {
            ToolProtocol.parseToolCalls(reasoning).forEach(::addUnique)
        }
        return merged
    }

    private data class ToolOutcome(
        val title: String,
        val output: String,
        val meta: String,
        val modifiedWorkspace: Boolean = false,
        val triggeredPreview: Boolean = false,
        val outputFilePath: String? = null,
        val outputFileName: String? = null,
        val openBrowserUrl: String? = null
    )

    private fun executeTool(config: LocalAiConfig, call: ParsedToolCall): ToolOutcome {
        val ws = config.activeWorkspace
        return try {
            val args = call.arguments
            when (call.name) {
                "list_files" -> {
                    val path = args.optString("path", "")
                    val files = workspaceManager.listFiles(ws, path)
                    val out = if (files.isEmpty()) "(empty workspace)" else files.joinToString("\n") {
                        "${it.relativePath} (${it.sizeBytes} B)"
                    }
                    ToolOutcome("list_files ${path.ifBlank { "." }}", out, "Workspace • $ws")
                }

                "read_file" -> {
                    val path = args.optString("path")
                    val out = workspaceManager.readFile(ws, path)
                    ToolOutcome("read_file $path", out, "Workspace • $ws")
                }

                "write_file" -> {
                    val path = args.optString("path")
                    val content = args.optString("content")
                    val out = workspaceManager.writeFile(ws, path, content)
                    val f = workspaceManager.resolveExistingFile(ws, path)
                    val isHtml = path.endsWith(".html", ignoreCase = true)
                    ToolOutcome(
                        title = "write_file $path",
                        output = out,
                        meta = "Saved file • $ws",
                        modifiedWorkspace = true,
                        triggeredPreview = isHtml,
                        outputFilePath = f?.absolutePath,
                        outputFileName = f?.name ?: path.substringAfterLast('/')
                    )
                }

                "write_base64_file" -> {
                    val path = args.optString("path")
                    val b64 = args.optString("base64").substringAfter("base64,", args.optString("base64"))
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    val out = workspaceManager.writeBinaryFile(ws, path, bytes)
                    val f = workspaceManager.resolveExistingFile(ws, path)
                    ToolOutcome(
                        title = "write_base64_file $path",
                        output = out,
                        meta = "Binary file • $ws",
                        modifiedWorkspace = true,
                        outputFilePath = f?.absolutePath,
                        outputFileName = f?.name ?: path.substringAfterLast('/')
                    )
                }

                "patch_file" -> {
                    val path = args.optString("path")
                    val find = args.optString("find")
                    val replace = args.optString("replace")
                    val out = workspaceManager.patchFile(ws, path, find, replace)
                    val f = workspaceManager.resolveExistingFile(ws, path)
                    val isHtml = path.endsWith(".html", ignoreCase = true)
                    ToolOutcome(
                        title = "patch_file $path",
                        output = out,
                        meta = "Patched file • $ws",
                        modifiedWorkspace = true,
                        triggeredPreview = isHtml,
                        outputFilePath = f?.absolutePath,
                        outputFileName = f?.name ?: path.substringAfterLast('/')
                    )
                }

                "delete_file" -> {
                    val path = args.optString("path")
                    val out = workspaceManager.deleteFile(ws, path)
                    ToolOutcome("delete_file $path", out, "Workspace • $ws", modifiedWorkspace = true)
                }

                "search_files" -> {
                    val query = args.optString("query")
                    val out = workspaceManager.searchFiles(ws, query)
                    ToolOutcome("search_files \"$query\"", out, "Workspace • $ws")
                }

                "preview_app" -> {
                    val path = args.optString("path", "index.html")
                    val f = workspaceManager.findPreviewHtml(ws)
                    val out = if (f != null) {
                        "Preview ready: ${f.name} (${f.length()} bytes). Tap 'Preview App' to launch."
                    } else {
                        "No HTML file found yet in workspace '$ws' (requested $path)."
                    }
                    ToolOutcome(
                        title = "preview_app $path",
                        output = out,
                        meta = "Workspace • $ws",
                        triggeredPreview = f != null
                    )
                }

                "export_file" -> {
                    val path = args.optString("path")
                    val targetName = args.optString("filename", path.substringAfterLast('/')).ifBlank {
                        path.substringAfterLast('/')
                    }
                    val f = workspaceManager.resolveExistingFile(ws, path)
                        ?: return ToolOutcome("export_file (not found)", "File not found in workspace: $path", "Workspace • $ws")
                    val savedPath = PhoneFileTools.exportToDownloads(context, targetName, f.readBytes())
                    ToolOutcome(
                        title = "export_file $targetName",
                        output = "Exported to $savedPath (${f.length()} bytes)",
                        meta = "Exported to Downloads/LocalAI",
                        outputFilePath = f.absolutePath,
                        outputFileName = targetName
                    )
                }

                "web_search" -> {
                    if (!config.allowInternet) {
                        ToolOutcome("web_search (blocked)", "Internet access is disabled. Check 'Allow Internet & Browser' in the side Access panel.", "Permission Off")
                    } else {
                        val query = args.optString("query")
                        val out = WebTools.searchWeb(query)
                        ToolOutcome("web_search \"$query\"", out, "Internet Search")
                    }
                }

                "web_fetch", "browse_url" -> {
                    if (!config.allowInternet) {
                        ToolOutcome("${call.name} (blocked)", "Internet access is disabled. Check 'Allow Internet & Browser' in the side Access panel.", "Permission Off")
                    } else {
                        val url = args.optString("url")
                        val out = WebTools.fetchUrl(url)
                        ToolOutcome("${call.name} $url", out, "Web Fetch")
                    }
                }

                "open_browser" -> {
                    if (!config.allowInternet) {
                        ToolOutcome("open_browser (blocked)", "Internet access is disabled. Check 'Allow Internet & Browser' in the side Access panel.", "Permission Off")
                    } else {
                        val url = args.optString("url").trim()
                        ToolOutcome(
                            title = "open_browser $url",
                            output = "Opened $url in the built-in browser.",
                            meta = "In-App Browser",
                            openBrowserUrl = url
                        )
                    }
                }

                "list_phone_files" -> {
                    if (!config.allowPhoneFiles) {
                        ToolOutcome("list_phone_files (blocked)", "Phone file access is disabled. Check 'Allow Phone Files' in the side Access panel.", "Permission Off")
                    } else {
                        val path = args.optString("path", "Download")
                        val out = PhoneFileTools.listPhoneFiles(context, path)
                        ToolOutcome("list_phone_files $path", out, "Phone Storage")
                    }
                }

                "read_phone_file" -> {
                    if (!config.allowPhoneFiles) {
                        ToolOutcome("read_phone_file (blocked)", "Phone file access is disabled. Check 'Allow Phone Files' in the side Access panel.", "Permission Off")
                    } else {
                        val path = args.optString("path")
                        val out = PhoneFileTools.readPhoneFile(context, path)
                        ToolOutcome("read_phone_file $path", out, "Phone Storage")
                    }
                }

                "write_phone_file" -> {
                    if (!config.allowPhoneFiles) {
                        ToolOutcome("write_phone_file (blocked)", "Phone file access is disabled. Check 'Allow Phone Files' in the side Access panel.", "Permission Off")
                    } else {
                        val path = args.optString("path")
                        val content = args.optString("content")
                        val (msg, file) = PhoneFileTools.writePhoneFile(context, path, content)
                        ToolOutcome(
                            title = "write_phone_file $path",
                            output = msg,
                            meta = "Phone Storage",
                            outputFilePath = file?.absolutePath,
                            outputFileName = path.substringAfterLast('/')
                        )
                    }
                }

                else -> ToolOutcome(
                    title = "unknown tool: ${call.name}",
                    output = "Tool '${call.name}' is not recognized.",
                    meta = "Tool Error"
                )
            }
        } catch (t: Throwable) {
            ToolOutcome(
                title = "${call.name} (error)",
                output = "Error: ${t.message ?: t.javaClass.simpleName}",
                meta = "Tool Error"
            )
        }
    }

    private fun extractInlineThink(raw: String): String {
        val m = Regex("<(?:think|thought)>([\\s\\S]*?)(?:</(?:think|thought)>|$)", RegexOption.IGNORE_CASE)
            .find(raw)
        if (m != null) return m.groupValues.getOrNull(1)?.trim().orEmpty()
        val m2 = Regex("<\\|channel>thought([\\s\\S]*?)(?:<channel\\||$)", RegexOption.IGNORE_CASE)
            .find(raw)
        return m2?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    private fun cleanForSpeech(text: String): String {
        return text
            .replace(Regex("```[\\s\\S]*?```"), " [code block] ")
            .replace(Regex("`([^`]*)`"), "$1")
            .replace(Regex("[#*_~>]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun findSentenceBoundary(text: String): Int {
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '.' || ch == '!' || ch == '?' || ch == '\n') {
                if (i == text.lastIndex || text[i + 1].isWhitespace()) {
                    return i + 1
                }
            }
        }
        return -1
    }
}
