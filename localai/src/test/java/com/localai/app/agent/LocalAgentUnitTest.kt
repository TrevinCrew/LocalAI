package com.localai.app.agent

import android.os.PowerManager
import com.localai.app.engine.LocalInferenceEngine
import com.localai.app.engine.LocalModelManager
import com.localai.app.engine.ModelTier
import com.localai.app.safety.DeviceHealthSnapshot
import com.localai.app.safety.SystemSafetyGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    fun parsesWebPhoneAndExportToolsFromTagsAndFences() {
        val text = """
            Checking the web and phone files.
            <tool_call>
            {"name": "web_search", "arguments": {"query": "pixel 11 pro xl specs"}}
            </tool_call>
            <tool_call>
            {"name": "web_fetch", "arguments": {"url": "https://example.com"}}
            </tool_call>
            <tool_call>
            {"name": "list_phone_files", "arguments": {"path": "Download"}}
            </tool_call>
            <tool_call>
            {"name": "write_phone_file", "arguments": {"path": "Download/LocalAI/out.txt", "content": "hello"}}
            </tool_call>
            <tool_call>
            {"name": "export_file", "arguments": {"path": "report.txt", "filename": "report.txt"}}
            </tool_call>
            <tool_call>
            {"name": "write_base64_file", "arguments": {"path": "icon.png", "base64": "AQID"}}
            </tool_call>
        """.trimIndent()

        val calls = ToolProtocol.parseToolCalls(text)
        assertEquals(6, calls.size)
        assertEquals(
            listOf("web_search", "web_fetch", "list_phone_files", "write_phone_file", "export_file", "write_base64_file"),
            calls.map { it.name }
        )

        val fenced = """
            ```json
            {"name": "web_search", "arguments": {"query": "kotlin android"}}
            ```
        """.trimIndent()
        val fencedCalls = ToolProtocol.parseToolCalls(fenced)
        assertEquals(1, fencedCalls.size)
        assertEquals("web_search", fencedCalls[0].name)
    }

    @Test
    fun webToolsHtmlToReadableTextStripsScriptsStylesAndDecodesEntities() {
        val html = """
            <html>
              <head>
                <title>Test &amp; Demo</title>
                <style>.hidden { display: none; }</style>
              </head>
              <body>
                <script>console.log("secret");</script>
                <h1>Hello &lt;World&gt;</h1>
                <p>Price is &#36;10 &nbsp; &quot;cool&quot; &amp; it&#39;s ready.</p>
                <!-- comment -->
                <div>Second line</div>
              </body>
            </html>
        """.trimIndent()

        val readable = WebTools.htmlToReadableText(html)
        assertTrue(readable.contains("Title: Test & Demo"))
        assertTrue(readable.contains("Hello <World>"))
        assertTrue(readable.contains("Price is \$10"))
        assertTrue(readable.contains("\"cool\" & it's ready."))
        assertTrue(readable.contains("Second line"))
        assertFalse(readable.contains("console.log"))
        assertFalse(readable.contains(".hidden"))
        assertFalse(readable.contains("comment"))
    }

    @Test
    fun workspaceCrudBinaryWritePathTraversalAndQuotaProtection() {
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

            wm.writeBinaryFile("demo", "assets/data.bin", byteArrayOf(1, 2, 3, 4))
            assertNotNull(wm.resolveExistingFile("demo", "assets/data.bin"))
            assertEquals(4L, wm.resolveExistingFile("demo", "assets/data.bin")?.length())

            var traversalBlocked = false
            try {
                wm.resolveSafeFile("demo", "../../etc/passwd")
            } catch (_: IllegalArgumentException) {
                traversalBlocked = true
            }
            assertTrue("Path traversal must be rejected", traversalBlocked)

            var oversizedBlocked = false
            try {
                wm.writeFile("demo", "huge.txt", "A".repeat(WorkspaceManager.MAX_SINGLE_FILE_BYTES + 10))
            } catch (_: IllegalArgumentException) {
                oversizedBlocked = true
            }
            assertTrue("Oversized file must be rejected", oversizedBlocked)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun calibratedSafetyGuardAllowsNormalAndroidStateAndBlocksRealDanger() {
        val gib = 1024L * 1024L * 1024L
        val mib = 1024L * 1024L

        val realisticPixel = DeviceHealthSnapshot(
            totalRamBytes = 16L * gib,
            availRamBytes = (2.2 * gib).toLong(),
            isLowMemory = false,
            thermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
            thermalLabel = "Warm+",
            batteryPercent = 10,
            isCharging = false,
            freeStorageBytes = 12L * gib
        )
        assertTrue(SystemSafetyGuard.checkCanLoadModel(realisticPixel, 2_700_000_000L, 4096).allowed)
        assertNull(SystemSafetyGuard.checkRuntimeTripReason(realisticPixel))
        assertTrue(SystemSafetyGuard.checkCanStoreBytes(realisticPixel, 9L * gib).allowed)

        // Still allows 350 MiB avail without lowMemory (since floor is 256 MiB)
        assertNull(SystemSafetyGuard.checkRuntimeTripReason(realisticPixel.copy(availRamBytes = 350L * mib)))

        // Blocks genuine danger:
        assertFalse(SystemSafetyGuard.checkCanLoadModel(realisticPixel, 7_300_000_000L, 16384).allowed)

        val smallPhone = realisticPixel.copy(totalRamBytes = 8L * gib)
        assertFalse(SystemSafetyGuard.checkCanLoadModel(smallPhone, 7_300_000_000L, 4096).allowed)

        val criticalHot = realisticPixel.copy(
            thermalStatus = PowerManager.THERMAL_STATUS_CRITICAL,
            thermalLabel = "CRITICAL"
        )
        assertFalse(SystemSafetyGuard.checkCanLoadModel(criticalHot, 2_700_000_000L, 4096).allowed)
        assertNotNull(SystemSafetyGuard.checkRuntimeTripReason(criticalHot))

        val starvedRam = realisticPixel.copy(availRamBytes = 200L * mib)
        assertNotNull(SystemSafetyGuard.checkRuntimeTripReason(starvedRam))
        assertFalse(
            SystemSafetyGuard.checkCanLoadModel(
                realisticPixel.copy(isLowMemory = true, availRamBytes = 300L * mib),
                2_700_000_000L,
                4096
            ).allowed
        )

        val deadBat = realisticPixel.copy(batteryPercent = 4, isCharging = false)
        assertFalse(SystemSafetyGuard.checkCanLoadModel(deadBat, 2_700_000_000L, 4096).allowed)
        assertNotNull(SystemSafetyGuard.checkRuntimeTripReason(deadBat))
        assertTrue(SystemSafetyGuard.checkCanLoadModel(deadBat.copy(isCharging = true), 2_700_000_000L, 4096).allowed)

        val tightDisk = realisticPixel.copy(freeStorageBytes = 6L * gib)
        assertFalse(SystemSafetyGuard.checkCanStoreBytes(tightDisk, 5L * gib).allowed)
        assertTrue(SystemSafetyGuard.checkCanStoreBytes(tightDisk, 4L * gib).allowed)
    }

    @Test
    fun catalogCoversLightMidLargeAbliteratedModelsAndVisionProjector() {
        val tiers = LocalModelManager.CATALOG.map { it.tier }.toSet()
        assertTrue(ModelTier.TIER_LIGHT in tiers)
        assertTrue(ModelTier.TIER_MID in tiers)
        assertTrue(ModelTier.TIER_LARGE in tiers)
        for (spec in LocalModelManager.CATALOG) {
            assertTrue("Model ${spec.id} must be abliterated", spec.fileName.contains("abliterated", ignoreCase = true))
            assertTrue("Model ${spec.id} must be GGUF", spec.fileName.endsWith(".gguf"))
            assertTrue("Model ${spec.id} must use HTTPS", spec.downloadUrl.startsWith("https://huggingface.co/"))
        }

        val visionModel = LocalModelManager.CATALOG.firstOrNull { it.supportsVision }
        assertNotNull("Expected at least one vision-capable abliterated model", visionModel)
        assertNotNull(visionModel?.mmprojFileName)
        assertTrue(visionModel?.mmprojDownloadUrl?.startsWith("https://huggingface.co/") == true)
    }

    @Test
    fun stripsThinkingTagsIncludingChannelThought() {
        val raw = "<think>planning step 1\nstep 2</think>\nFinal answer here."
        assertEquals("Final answer here.", LocalInferenceEngine.stripThinkBlocks(raw))

        val gemma = "<|channel>thought\nlet me think<channel|>Visible answer."
        assertEquals("Visible answer.", LocalInferenceEngine.stripThinkBlocks(gemma))

        val unclosed = "Hello <think>still thinking..."
        assertEquals("Hello", LocalInferenceEngine.stripOpenOrClosedThinkBlocks(unclosed))
    }
}
