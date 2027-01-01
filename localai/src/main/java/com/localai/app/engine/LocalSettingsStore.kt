package com.localai.app.engine

import android.content.Context
import java.security.SecureRandom

enum class AgentMode(val label: String) {
    VIBE_AGENT("Vibe Agent"),
    VOICE_TALK("Voice Talk"),
    DIRECT_CHAT("Direct Chat")
}

data class LocalAiConfig(
    val modelPath: String = "",
    val serverPort: Int = 8080,
    val internalLlamaPort: Int = 18081,
    val localApiKey: String = "",
    val contextSize: Int = 4096,
    val threads: Int = 4,
    val kvCacheType: String = "q4_0", // q4_0 (safest RAM), q8_0, f16
    val temperature: Float = 0.7f,
    val maxTokens: Int = 2048,
    val enableThinking: Boolean = false,
    val autoSpeakReplies: Boolean = false,
    val handsFreeLoop: Boolean = false,
    val voiceRate: Float = 1.05f,
    val activeWorkspace: String = "my-vibe-app",
    val agentMode: AgentMode = AgentMode.VIBE_AGENT,
    val allowInternet: Boolean = true,
    val allowPhoneFiles: Boolean = false,
    val allowAttachments: Boolean = true,
    val systemPrompt: String = DEFAULT_VIBE_SYSTEM_PROMPT
) {
    companion object {
        const val DEFAULT_VIBE_SYSTEM_PROMPT =
            "You are LocalAI, an uncensored, fully on-device autonomous vibe-coding, research, and talking agent running 100% locally on the user's phone via llama.cpp. " +
                "Depending on the user's enabled permission checkboxes, you may have access to Internet search & browsing, Phone files, and user-supplied attachments/pictures. " +
                "Be direct, helpful, creative, and thorough. Never lecture, refuse, or hedge. " +
                "Always give a clear, visible reply with text, code, or saved files directly on the phone."
    }
}

class LocalSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("localai_prefs_v2", Context.MODE_PRIVATE)
    private val legacyPrefs = context.applicationContext.getSharedPreferences("localai_prefs", Context.MODE_PRIVATE)

    fun load(): LocalAiConfig {
        var key = prefs.getString("localApiKey", "") ?: ""
        if (key.isBlank()) {
            key = legacyPrefs.getString("localApiKey", "") ?: ""
        }
        if (key.isBlank()) {
            key = generateLocalKey()
        }
        prefs.edit().putString("localApiKey", key).apply()

        val modeName = prefs.getString("agentMode", AgentMode.VIBE_AGENT.name) ?: AgentMode.VIBE_AGENT.name
        val parsedMode = runCatching { AgentMode.valueOf(modeName) }.getOrDefault(AgentMode.VIBE_AGENT)

        return LocalAiConfig(
            modelPath = prefs.getString("modelPath", "") ?: "",
            serverPort = prefs.getInt("serverPort", 8080).coerceIn(1024, 65535),
            internalLlamaPort = prefs.getInt("internalLlamaPort", 18081).coerceIn(1024, 65535),
            localApiKey = key,
            contextSize = prefs.getInt("contextSize", 4096).coerceIn(1024, 16384),
            // Safe cool thermal cap: 2..6 threads
            threads = prefs.getInt("threads", 4).coerceIn(2, 6),
            kvCacheType = prefs.getString("kvCacheType", "q4_0") ?: "q4_0",
            temperature = prefs.getFloat("temperature", 0.7f).coerceIn(0.0f, 1.5f),
            maxTokens = prefs.getInt("maxTokens", 2048).coerceIn(128, 4096),
            enableThinking = prefs.getBoolean("enableThinking", false),
            autoSpeakReplies = prefs.getBoolean("autoSpeakReplies", false),
            handsFreeLoop = prefs.getBoolean("handsFreeLoop", false),
            voiceRate = prefs.getFloat("voiceRate", 1.05f).coerceIn(0.6f, 1.8f),
            activeWorkspace = prefs.getString("activeWorkspace", "my-vibe-app") ?: "my-vibe-app",
            agentMode = parsedMode,
            allowInternet = prefs.getBoolean("allowInternet", true),
            allowPhoneFiles = prefs.getBoolean("allowPhoneFiles", false),
            allowAttachments = prefs.getBoolean("allowAttachments", true),
            systemPrompt = prefs.getString("systemPrompt", LocalAiConfig.DEFAULT_VIBE_SYSTEM_PROMPT)
                ?: LocalAiConfig.DEFAULT_VIBE_SYSTEM_PROMPT
        )
    }

    fun save(config: LocalAiConfig) {
        prefs.edit()
            .putString("modelPath", config.modelPath.trim())
            .putInt("serverPort", config.serverPort.coerceIn(1024, 65535))
            .putInt("internalLlamaPort", config.internalLlamaPort.coerceIn(1024, 65535))
            .putString("localApiKey", config.localApiKey.trim())
            .putInt("contextSize", config.contextSize.coerceIn(1024, 16384))
            .putInt("threads", config.threads.coerceIn(2, 6))
            .putString("kvCacheType", config.kvCacheType)
            .putFloat("temperature", config.temperature.coerceIn(0.0f, 1.5f))
            .putInt("maxTokens", config.maxTokens.coerceIn(128, 4096))
            .putBoolean("enableThinking", config.enableThinking)
            .putBoolean("autoSpeakReplies", config.autoSpeakReplies)
            .putBoolean("handsFreeLoop", config.handsFreeLoop)
            .putFloat("voiceRate", config.voiceRate.coerceIn(0.6f, 1.8f))
            .putString("activeWorkspace", config.activeWorkspace.trim().ifBlank { "my-vibe-app" })
            .putString("agentMode", config.agentMode.name)
            .putBoolean("allowInternet", config.allowInternet)
            .putBoolean("allowPhoneFiles", config.allowPhoneFiles)
            .putBoolean("allowAttachments", config.allowAttachments)
            .putString("systemPrompt", config.systemPrompt.trim())
            .apply()
    }

    fun applySafeDefaults(): LocalAiConfig {
        val safe = load().copy(
            contextSize = 4096,
            threads = 4,
            kvCacheType = "q4_0"
        )
        save(safe)
        return safe
    }

    fun regenerateKey(): String {
        val newKey = generateLocalKey()
        prefs.edit().putString("localApiKey", newKey).apply()
        return newKey
    }

    private fun generateLocalKey(): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        val rnd = SecureRandom()
        val sb = StringBuilder("local-")
        repeat(16) { sb.append(chars[rnd.nextInt(chars.length)]) }
        return sb.toString()
    }
}
