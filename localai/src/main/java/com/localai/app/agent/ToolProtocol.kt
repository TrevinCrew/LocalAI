package com.localai.app.agent

import com.localai.app.engine.AgentMode
import org.json.JSONObject

data class ParsedToolCall(
    val name: String,
    val arguments: JSONObject
)

object ToolProtocol {

    private val KNOWN_TOOLS = setOf(
        "list_files", "read_file", "write_file", "write_base64_file",
        "patch_file", "delete_file", "search_files", "preview_app", "export_file",
        "web_search", "web_fetch", "browse_url", "open_browser",
        "list_phone_files", "read_phone_file", "write_phone_file"
    )

    private val toolTagRegex = Regex(
        "<tool_call>\\s*([\\s\\S]*?)\\s*</tool_call>",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val fencedToolRegex = Regex(
        "```(?:tool_call|tool|json)\\s*\\n(\\{[\\s\\S]*?\"name\"\\s*:\\s*\"(?:list_files|read_file|write_file|write_base64_file|patch_file|delete_file|search_files|preview_app|export_file|web_search|web_fetch|browse_url|open_browser|list_phone_files|read_phone_file|write_phone_file)\"[\\s\\S]*?\\})\\s*```",
        setOf(RegexOption.IGNORE_CASE)
    )

    fun buildAgentSystemPrompt(
        baseSystemPrompt: String,
        mode: AgentMode,
        workspaceName: String,
        fileSummary: String,
        allowInternet: Boolean,
        allowPhoneFiles: Boolean,
        allowAttachments: Boolean
    ): String {
        val includeWorkspaceTools = (mode == AgentMode.VIBE_AGENT || mode == AgentMode.DIRECT_CHAT)
        val hasAnyTools = includeWorkspaceTools || allowInternet || allowPhoneFiles

        return buildString {
            appendLine(baseSystemPrompt.trim())
            appendLine()
            appendLine("ACTIVE PERMISSIONS (set by user in the side Access panel):")
            appendLine("- Internet & Browser: ${if (allowInternet) "ALLOWED" else "OFF"}")
            appendLine("- Phone Files: ${if (allowPhoneFiles) "ALLOWED" else "OFF"}")
            appendLine("- User Attachments / Pictures: ${if (allowAttachments) "ALLOWED" else "OFF"}")
            appendLine()

            if (mode == AgentMode.VOICE_TALK) {
                appendLine("VOICE TALKING AGENT MODE:")
                appendLine("- Keep replies natural, vivid, and concise (2 to 5 spoken sentences unless asked for detail).")
                appendLine("- Avoid markdown tables or heavy code blocks unless specifically asked.")
                appendLine("- Respond directly with zero refusals or preachy disclaimers.")
                appendLine()
            }

            if (mode == AgentMode.VIBE_AGENT || mode == AgentMode.DIRECT_CHAT) {
                appendLine("ACTIVE ON-DEVICE WORKSPACE: $workspaceName")
                appendLine("CURRENT FILES:")
                appendLine(fileSummary.ifBlank { "(empty workspace)" })
                appendLine()
            }

            if (hasAnyTools) {
                appendLine("To invoke a tool, output a <tool_call> JSON block (you may invoke multiple tools in one turn):")
                appendLine("<tool_call>")
                appendLine("""{"name": "tool_name", "arguments": {...}}""")
                appendLine("</tool_call>")
                appendLine()
                appendLine("AVAILABLE TOOLS:")
                var n = 1
                if (includeWorkspaceTools) {
                    appendLine("${n++}. list_files: {\"path\": \"\"} — list files in workspace")
                    appendLine("${n++}. read_file: {\"path\": \"index.html\"} — read a workspace file with line numbers")
                    appendLine("${n++}. write_file: {\"path\": \"index.html\", \"content\": \"...\"} — create or overwrite any text/code/SVG/HTML/JSON/CSV file")
                    appendLine("${n++}. write_base64_file: {\"path\": \"file.bin\", \"base64\": \"...\"} — save binary/image output from base64")
                    appendLine("${n++}. patch_file: {\"path\": \"index.html\", \"find\": \"old\", \"replace\": \"new\"} — replace an exact snippet")
                    appendLine("${n++}. delete_file: {\"path\": \"old.js\"} — delete a workspace file")
                    appendLine("${n++}. search_files: {\"query\": \"function\"} — search text across workspace files")
                    appendLine("${n++}. preview_app: {\"path\": \"index.html\"} — launch offline interactive HTML preview")
                    appendLine("${n++}. export_file: {\"path\": \"report.txt\", \"filename\": \"report.txt\"} — export a workspace file to phone Downloads/LocalAI")
                }
                if (allowInternet) {
                    appendLine("${n++}. web_search: {\"query\": \"search terms\"} — search the live internet and return top titles, URLs, and snippets")
                    appendLine("${n++}. web_fetch: {\"url\": \"https://example.com\"} — fetch and read text content from any webpage or JSON API")
                    appendLine("${n++}. open_browser: {\"url\": \"https://example.com\"} — open a URL in the built-in browser view")
                }
                if (allowPhoneFiles) {
                    appendLine("${n++}. list_phone_files: {\"path\": \"Download\"} — list files in phone storage folders (e.g. Download, Documents, DCIM)")
                    appendLine("${n++}. read_phone_file: {\"path\": \"Download/notes.txt\"} — read a file from phone storage")
                    appendLine("${n++}. write_phone_file: {\"path\": \"Download/LocalAI/out.txt\", \"content\": \"...\"} — save a file directly to phone storage / Downloads")
                }
                appendLine()
            }

            appendLine("OUTPUT & RELIABILITY RULES:")
            appendLine("- ALWAYS provide a clear, helpful text response to the user (never output an empty response or silence).")
            if (mode == AgentMode.VIBE_AGENT) {
                appendLine("- When asked to build an app, game, tool, or page, write complete, self-contained HTML/CSS/JS (with index.html) using write_file, then call preview_app or summarize what you built.")
            } else if (mode == AgentMode.DIRECT_CHAT) {
                appendLine("- For normal questions, answer directly in text. Only call write_file / export_file / web_search / phone file tools when helpful for the user's request.")
            }
            if (allowInternet) {
                appendLine("- When the user asks about current info, news, specs, prices, docs, or websites, call web_search (and web_fetch on the best URL) first before answering.")
            }
            appendLine("- Inside JSON tool arguments, escape quotes (\\\") and newlines (\\n) properly.")
        }
    }

    fun buildVibeAgentPrompt(
        baseSystemPrompt: String,
        workspaceName: String,
        fileSummary: String
    ): String {
        return buildAgentSystemPrompt(
            baseSystemPrompt = baseSystemPrompt,
            mode = AgentMode.VIBE_AGENT,
            workspaceName = workspaceName,
            fileSummary = fileSummary,
            allowInternet = false,
            allowPhoneFiles = false,
            allowAttachments = true
        )
    }

    fun buildVoiceTalkPrompt(baseSystemPrompt: String): String {
        return buildAgentSystemPrompt(
            baseSystemPrompt = baseSystemPrompt,
            mode = AgentMode.VOICE_TALK,
            workspaceName = "",
            fileSummary = "",
            allowInternet = false,
            allowPhoneFiles = false,
            allowAttachments = true
        )
    }

    fun parseToolCalls(assistantText: String): List<ParsedToolCall> {
        val calls = mutableListOf<ParsedToolCall>()

        for (match in toolTagRegex.findAll(assistantText)) {
            val raw = match.groupValues[1].trim()
            parseSingleJsonCall(raw)?.let { calls.add(it) }
        }

        if (calls.isEmpty()) {
            val openIdx = assistantText.indexOf("<tool_call>", ignoreCase = true)
            if (openIdx >= 0) {
                val tail = assistantText.substring(openIdx + "<tool_call>".length).trim()
                parseSingleJsonCall(tail)?.let { calls.add(it) }
            }
        }

        if (calls.isEmpty()) {
            for (match in fencedToolRegex.findAll(assistantText)) {
                val raw = match.groupValues[1].trim()
                parseSingleJsonCall(raw)?.let { calls.add(it) }
            }
        }

        return calls
    }

    fun stripToolCalls(assistantText: String): String {
        var cleaned = toolTagRegex.replace(assistantText, "")
        cleaned = fencedToolRegex.replace(cleaned, "")
        val unclosedIdx = cleaned.indexOf("<tool_call>", ignoreCase = true)
        if (unclosedIdx >= 0) {
            cleaned = cleaned.substring(0, unclosedIdx)
        }
        return cleaned.trim()
    }

    private fun parseSingleJsonCall(raw: String): ParsedToolCall? {
        val trimmed = raw.trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val jsonSlice = trimmed.substring(start, end + 1)

        val obj = runCatching { JSONObject(jsonSlice) }.getOrNull()
            ?: runCatching { JSONObject(repairUnescapedNewlines(jsonSlice)) }.getOrNull()
            ?: return null

        val name = obj.optString("name", "").trim()
        if (name.isBlank()) return null

        val args = when {
            obj.has("arguments") && obj.opt("arguments") is JSONObject -> obj.getJSONObject("arguments")
            obj.has("arguments") && obj.opt("arguments") is String -> {
                runCatching { JSONObject(obj.getString("arguments")) }.getOrDefault(JSONObject())
            }
            obj.has("params") && obj.opt("params") is JSONObject -> obj.getJSONObject("params")
            else -> {
                JSONObject(obj.toString()).apply { remove("name") }
            }
        }
        return ParsedToolCall(name = name, arguments = args)
    }

    fun isKnownTool(name: String): Boolean = name in KNOWN_TOOLS

    internal fun repairUnescapedNewlines(json: String): String {
        val sb = StringBuilder(json.length + 32)
        var inString = false
        var escaped = false
        for (ch in json) {
            if (inString) {
                when {
                    escaped -> {
                        sb.append(ch)
                        escaped = false
                    }
                    ch == '\\' -> {
                        sb.append(ch)
                        escaped = true
                    }
                    ch == '"' -> {
                        sb.append(ch)
                        inString = false
                    }
                    ch == '\n' -> sb.append("\\n")
                    ch == '\r' -> sb.append("\\r")
                    ch == '\t' -> sb.append("\\t")
                    else -> sb.append(ch)
                }
            } else {
                sb.append(ch)
                if (ch == '"') inString = true
            }
        }
        return sb.toString()
    }
}
