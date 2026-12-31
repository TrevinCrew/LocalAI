package com.localai.app.agent

import com.localai.app.engine.LocalInferenceEngine
import com.localai.app.engine.LocalModelManager
import com.localai.app.engine.ModelTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class LocalAgentUnitTest {

    @Test
    fun parsesStandardAndMultiLineToolCalls() {
        val output = """
            Sure, I'll create index.html right now.
            <tool_call>
            {"name": "write_file", "arguments": {"path": "index.html", "content": "<html>
            <body>Hello LocalAI</body>
            </html>"}}
            </tool_call>
        """.trimIndent()

        val calls = ToolProtocol.parseToolCalls(output)
        assertEquals(1, calls.size)
        assertEquals("write_file", calls[0].name)
        assertEquals("index.html", calls[0].arguments.getString("path"))
        assertTrue(calls[0].arguments.getString("content").contains("Hello LocalAI"))
        assertEquals("Sure, I'll create index.html right now.", ToolProtocol.stripToolCalls(output))
    }

    @Test
    fun workspaceCrudAndPathTraversalProtection() {
        val tmpDir = Files.createTempDirectory("localai_ws_test").toFile()
        try {
            val wm = WorkspaceManager(tmpDir)
            wm.writeFile("demo", "index.html", "<h1>Hi</h1>\n<p>Vibe</p>")
            val files = wm.listFiles("demo")
            assertEquals(1, files.size)
            assertEquals("index.html", files[0].relativePath)

            wm.patchFile("demo", "index.html", "Vibe", "LocalAI")
            assertTrue(wm.readFile("demo", "index.html").contains("LocalAI"))
            assertNotNull(wm.findPreviewHtml("demo"))

            var blocked = false
            try {
                wm.resolveSafeFile("demo", "../../etc/passwd")
            } catch (_: IllegalArgumentException) {
                blocked = true
            }
            assertTrue("Path traversal must be rejected", blocked)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun catalogCovers8B12B14BAllAbliteratedAndDirectUrls() {
        val tiers = LocalModelManager.CATALOG.map { it.tier }.toSet()
        assertTrue(ModelTier.TIER_8B in tiers)
        assertTrue(ModelTier.TIER_12B in tiers)
        assertTrue(ModelTier.TIER_14B in tiers)
        for (spec in LocalModelManager.CATALOG) {
            assertTrue("Model ${spec.id} must be abliterated", spec.fileName.contains("abliterated", ignoreCase = true))
            assertTrue("Model ${spec.id} must be GGUF", spec.fileName.endsWith(".gguf"))
            assertTrue("Model ${spec.id} must point to HuggingFace", spec.downloadUrl.startsWith("https://huggingface.co/"))
        }
    }

    @Test
    fun stripsThinkingTagsCleanly() {
        val raw = "<think>planning step 1\nstep 2</think>\nFinal answer here."
        assertEquals("Final answer here.", LocalInferenceEngine.stripThinkBlocks(raw))
    }
}
