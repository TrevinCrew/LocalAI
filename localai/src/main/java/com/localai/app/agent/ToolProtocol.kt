package com.localai.app.agent

import org.json.JSONObject

data class ParsedToolCall(
    val name: String,
    val arguments: JSONObject
)

object ToolProtocol {

    private val toolTagRegex = Regex(
        "<tool_call>\\s*([\\s\\S]*?)\\s*</tool_call>",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val fencedToolRegex = Regex(
        "```(?:tool_call|tool|json)\\s*\\n(\\{[\\s\\S]*?\"name\"\\s*:\\s*\"(?:list_files|read_file|write_file|patch_file|delete_file|search_files|run_shell|preview_app)\"[\\s\\S]*?\\})\\s*```",
        setOf(RegexOption.IGNORE_CASE)
    )

    fun buildVibeAgentPrompt(
        baseSystemPrompt: String,
        workspaceName: String,
        fileSummary: String
    ): String {
        return buildString {
            appendLine(baseSystemPrompt.trim())
            appendLine()
            appendLine("ACTIVE ON-DEVICE WORKSPACE: $workspaceName")
            appendLine("CURRENT FILES:")
            appendLine(fileSummary.ifBlank { "(empty workspace)" })
            appendLine()
            appendLine("You have local tools to inspect, create, edit, and run code directly on this phone.")
            appendLine("To invoke a tool, output a <tool_call> JSON block (you may invoke multiple tools in one turn):")
            appendLine("<tool_call>")
            appendLine("""{"name": "tool_name", "arguments": {...}}""")
            appendLine("</tool_call>")
            appendLine()
            appendLine("AVAILABLE TOOLS:")
            appendLine("1. list_files: {\"path\": \"\"} — list files in workspace")
            appendLine("2. read_file: {\"path\": \"index.html\"} — read a file with line numbers")
            appendLine("3. write_file: {\"path\": \"index.html\", \"content\": \"...\"} — create or overwrite a file completely")
            appendLine("4. patch_file: {\"path\": \"index.html\", \"find\": \"old\", \"replace\": \"new\"} — replace an exact snippet")
            appendLine("5. delete_file: {\"path\": \"old.js\"} — delete a file")
            appendLine("6. search_files: {\"query\": \"function\"} — search text across workspace files")
            appendLine("7. run_shell: {\"command\": \"ls -la\"} — run a quick shell command in the workspace folder")
            appendLine("8. preview_app: {\"path\": \"index.html\"} — signal that the web app is ready for live interactive preview")
            appendLine()
            appendLine("VIBE CODING GUIDELINES:")
            appendLine("- When the user asks to build an app, game, tool, or page, write complete, self-contained HTML/CSS/JS (with index.html) using write_file so they can tap Preview and run it immediately offline.")
            appendLine("- Make designs modern, polished, mobile-touch-friendly, and bug-free.")
            appendLine("- After writing files, call preview_app or summarize what you built clearly and concisely.")
            appendLine("- Inside JSON arguments, escape quotes (\\\") and newlines (\\n) properly.")
        }
    }

    fun buildVoiceTalkPrompt(baseSystemPrompt: String): String {
        return buildString {
            appendLine(baseSystemPrompt.trim())
            appendLine()
            appendLine("VOICE TALKING AGENT MODE:")
            appendLine("- You are having a live spoken conversation directly on the user's phone.")
            appendLine("- Keep replies natural, vivid, and concise (2 to 5 spoken sentences unless asked for detail).")
            appendLine("- Avoid markdown tables, heavy formatting, or raw code blocks unless specifically asked.")
            appendLine("- Respond directly with zero refusals or preachy disclaimers.")
        }
    }

    fun parseToolCalls(assistantText: String): List<ParsedToolCall> {
        val calls = mutableListOf<ParsedToolCall>()

        for (match in toolTagRegex.findAll(assistantText)) {
            val raw = match.groupValues[1].trim()
            parseSingleJsonCall(raw)?.let { calls.add(it) }
        }

        if (calls.isEmpty()) {
            // Fallback: handle unclosed <tool_call> at end of stream
            val openIdx = assistantText.indexOf("<tool_call>", ignoreCase = true)
            if (openIdx >= 0) {
                val tail = assistantText.substring(openIdx + "<tool_call>".length).trim()
                parseSingleJsonCall(tail)?.let { calls.add(it) }
            }
        }

        if (calls.isEmpty()) {
            // Fallback: fenced JSON tool blocks emitted by some 8B/12B models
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
                // Model put arguments flat at top level alongside "name"
                JSONObject(obj.toString()).apply { remove("name") }
            }
        }
        return ParsedToolCall(name = name, arguments = args)
    }

    /**
     * Repairs raw unescaped newlines inside JSON string literals, a frequent quirk
     * when 8B–14B local models emit multi-line code inside write_file.
     */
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
