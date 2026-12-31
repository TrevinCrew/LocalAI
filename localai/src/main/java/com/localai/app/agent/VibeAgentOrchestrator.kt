package com.localai.app.agent

import android.content.Context
import com.localai.app.engine.AgentMode
import com.localai.app.engine.ChatMessageDto
import com.localai.app.engine.LocalAiConfig
import com.localai.app.engine.LocalInferenceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    val hasPreviewAction: Boolean = false
)

interface AgentListener {
    fun onStatus(status: String)
    fun onAssistantDraftStarted(entryId: Long)
    fun onAssistantDraftUpdated(entryId: Long, visibleText: String, reasoningText: String, tokensPerSec: Double)
    fun onAssistantDraftFinished(entryId: Long, finalText: String, reasoningText: String, meta: String, showPreview: Boolean)
    fun onToolExecuted(entry: TimelineEntry)
    fun onWorkspaceChanged()
    fun onSpeakSentence(sentence: String)
}

/**
 * Autonomous on-device Antigravity-style vibe-coding & talking agent orchestrator.
 * Runs multi-step tool loops directly against LocalInferenceEngine (llama.cpp on 127.0.0.1).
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
        listener: AgentListener
    ) = withContext(Dispatchers.IO) {
        cancelled = false
        conversationHistory.add(ChatMessageDto("user", userText))

        // Trim older history so context stays snappy on 8B/12B/14B models
        while (conversationHistory.size > 24) {
            conversationHistory.removeAt(0)
        }

        val maxSteps = if (config.agentMode == AgentMode.VIBE_AGENT) 8 else 1
        var previewTriggered = false

        for (step in 1..maxSteps) {
            if (cancelled) break

            val systemPrompt = when (config.agentMode) {
                AgentMode.VIBE_AGENT -> {
                    val files = workspaceManager.listFiles(config.activeWorkspace)
                    val summary = files.take(40).joinToString("\n") {
                        "- ${it.relativePath} (${it.sizeBytes} B)"
                    }
                    ToolProtocol.buildVibeAgentPrompt(
                        baseSystemPrompt = config.systemPrompt,
                        workspaceName = config.activeWorkspace,
                        fileSummary = summary
                    )
                }
                AgentMode.VOICE_TALK -> ToolProtocol.buildVoiceTalkPrompt(config.systemPrompt)
                AgentMode.DIRECT_CHAT -> config.systemPrompt
            }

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
                val visible = LocalInferenceEngine.stripThinkBlocks(fullRaw)
                val inlineThink = extractInlineThink(fullRaw)
                val combinedReasoning = buildString {
                    if (rawReasoningAcc.isNotEmpty()) append(rawReasoningAcc)
                    if (inlineThink.isNotEmpty()) {
                        if (isNotEmpty()) append("\n")
                        append(inlineThink)
                    }
                }

                listener.onAssistantDraftUpdated(draftId, visible, combinedReasoning, tps)

                // Sentence-by-sentence streaming TTS for low-latency talking mode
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
                    finalText = "[Local Engine Error] ${result.error ?: "Unknown error"}",
                    reasoningText = "",
                    meta = "Error",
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

            val toolCalls = if (config.agentMode == AgentMode.VIBE_AGENT) {
                ToolProtocol.parseToolCalls(strippedContent)
            } else {
                emptyList()
            }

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
                conversationHistory.add(ChatMessageDto("assistant", strippedContent))
                val hasHtml = workspaceManager.findPreviewHtml(config.activeWorkspace) != null
                listener.onAssistantDraftFinished(
                    entryId = draftId,
                    finalText = displayProse.ifBlank { "(Done)" },
                    reasoningText = combinedReasoning,
                    meta = speedMeta,
                    showPreview = previewTriggered || (config.agentMode == AgentMode.VIBE_AGENT && hasHtml)
                )

                // Flush any remaining unspoken speech text
                if (shouldSpeakStream) {
                    val cleanAll = cleanForSpeech(displayProse)
                    if (spokenIndex < cleanAll.length) {
                        val rem = cleanAll.substring(spokenIndex).trim()
                        if (rem.isNotEmpty()) listener.onSpeakSentence(rem)
                    }
                }
                return@withContext
            }

            // Record assistant tool-call turn & finish prose bubble
            conversationHistory.add(ChatMessageDto("assistant", strippedContent))
            listener.onAssistantDraftFinished(
                entryId = draftId,
                finalText = displayProse.ifBlank { "Executing ${toolCalls.size} workspace tool(s)..." },
                reasoningText = combinedReasoning,
                meta = "$speedMeta • step $step/$maxSteps",
                showPreview = false
            )

            val toolResultsBuilder = StringBuilder()
            for (call in toolCalls) {
                if (cancelled) break
                val (summaryTitle, outputText, didModifyWorkspace, didTriggerPreview) =
                    executeTool(config.activeWorkspace, call)

                if (didModifyWorkspace) listener.onWorkspaceChanged()
                if (didTriggerPreview) previewTriggered = true

                listener.onToolExecuted(
                    TimelineEntry(
                        role = TimelineRole.TOOL,
                        title = summaryTitle,
                        body = outputText.take(1200),
                        meta = "On-device tool • ${config.activeWorkspace}",
                        hasPreviewAction = didTriggerPreview
                    )
                )

                toolResultsBuilder.appendLine("<tool_result name=\"${call.name}\">")
                toolResultsBuilder.appendLine(outputText.take(4000))
                toolResultsBuilder.appendLine("</tool_result>")
            }

            conversationHistory.add(
                ChatMessageDto(
                    role = "user",
                    content = "Tool execution results:\n$toolResultsBuilder\nContinue your task or provide your final answer."
                )
            )
        }
    }

    private data class ToolOutcome(
        val title: String,
        val output: String,
        val modifiedWorkspace: Boolean,
        val triggeredPreview: Boolean
    )

    private fun executeTool(workspaceName: String, call: ParsedToolCall): ToolOutcome {
        return try {
            val args = call.arguments
            when (call.name) {
                "list_files" -> {
                    val path = args.optString("path", "")
                    val files = workspaceManager.listFiles(workspaceName, path)
                    val out = if (files.isEmpty()) "(empty workspace)" else files.joinToString("\n") {
                        "${it.relativePath} (${it.sizeBytes} B)"
                    }
                    ToolOutcome("list_files ${path.ifBlank { "." }}", out, false, false)
                }

                "read_file" -> {
                    val path = args.optString("path")
                    val out = workspaceManager.readFile(workspaceName, path)
                    ToolOutcome("read_file $path", out, false, false)
                }

                "write_file" -> {
                    val path = args.optString("path")
                    val content = args.optString("content")
                    val out = workspaceManager.writeFile(workspaceName, path, content)
                    val isHtml = path.endsWith(".html", ignoreCase = true)
                    ToolOutcome("write_file $path", out, true, isHtml)
                }

                "patch_file" -> {
                    val path = args.optString("path")
                    val find = args.optString("find")
                    val replace = args.optString("replace")
                    val out = workspaceManager.patchFile(workspaceName, path, find, replace)
                    val isHtml = path.endsWith(".html", ignoreCase = true)
                    ToolOutcome("patch_file $path", out, true, isHtml)
                }

                "delete_file" -> {
                    val path = args.optString("path")
                    val out = workspaceManager.deleteFile(workspaceName, path)
                    ToolOutcome("delete_file $path", out, true, false)
                }

                "search_files" -> {
                    val query = args.optString("query")
                    val out = workspaceManager.searchFiles(workspaceName, query)
                    ToolOutcome("search_files \"$query\"", out, false, false)
                }

                "run_shell" -> {
                    val cmd = args.optString("command")
                    val out = workspaceManager.runLocalShell(workspaceName, cmd)
                    ToolOutcome("run_shell: ${cmd.take(48)}", out, true, false)
                }

                "preview_app" -> {
                    val path = args.optString("path", "index.html")
                    val f = workspaceManager.findPreviewHtml(workspaceName)
                    val out = if (f != null) {
                        "Preview ready: ${f.name} (${f.length()} bytes). Tap 'Preview App' to launch."
                    } else {
                        "No HTML file found yet in workspace '$workspaceName' (requested $path)."
                    }
                    ToolOutcome("preview_app $path", out, false, f != null)
                }

                else -> ToolOutcome("unknown tool: ${call.name}", "Unsupported tool '${call.name}'", false, false)
            }
        } catch (t: Throwable) {
            ToolOutcome(
                "${call.name} (error)",
                "Error: ${t.message ?: t.javaClass.simpleName}",
                false,
                false
            )
        }
    }

    private fun extractInlineThink(raw: String): String {
        val m = Regex("<(?:think|thought)>([\\s\\S]*?)(?:</(?:think|thought)>|$)", RegexOption.IGNORE_CASE)
            .find(raw)
        return m?.groupValues?.getOrNull(1)?.trim().orEmpty()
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
