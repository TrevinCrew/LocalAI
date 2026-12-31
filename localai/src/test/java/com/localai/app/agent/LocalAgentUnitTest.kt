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
    fun workspaceCrudPathTraversalAndSizeQuotaProtection() {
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
    fun safetyGuardBlocksUnsafeRamThermalBatteryAndStorage() {
        val gib = 1024L * 1024L * 1024L
        val healthyPixel16Gb = DeviceHealthSnapshot(
            totalRamBytes = 16L * gib,
            availRamBytes = 9L * gib,
            isLowMemory = false,
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalLabel = "Cool",
            batteryPercent = 85,
            isCharging = false,
            freeStorageBytes = 64L * gib
        )
        // Healthy 16 GB Pixel allows 14B (8.4 GiB) at ctx 4096
        assertTrue(SystemSafetyGuard.checkCanLoadModel(healthyPixel16Gb, 9_000_000_000L, 4096).allowed)
        assertNull(SystemSafetyGuard.checkRuntimeTripReason(healthyPixel16Gb))

        // Blocks extreme ctx 8192 on 14B
        assertFalse(SystemSafetyGuard.checkCanLoadModel(healthyPixel16Gb, 9_000_000_000L, 8192).allowed)

        // Blocks 14B on an 8 GB phone
        val smallPhone = healthyPixel16Gb.copy(totalRamBytes = 8L * gib, availRamBytes = 4L * gib)
        assertFalse(SystemSafetyGuard.checkCanLoadModel(smallPhone, 8_100_000_000L, 4096).allowed)

        // Blocks & runtime-trips when phone is hot (SEVERE)
        val hotPhone = healthyPixel16Gb.copy(
            thermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
            thermalLabel = "HOT (Severe)"
        )
        assertFalse(SystemSafetyGuard.checkCanLoadModel(hotPhone, 5_000_000_000L, 4096).allowed)
        assertNotNull(SystemSafetyGuard.checkRuntimeTripReason(hotPhone))

        // Runtime-trips when free RAM falls below 1.5 GiB
        val lowRam = healthyPixel16Gb.copy(availRamBytes = 1L * gib)
        assertNotNull(SystemSafetyGuard.checkRuntimeTripReason(lowRam))

        // Blocks when battery <= 12% unplugged (allows when charging)
        val lowBatUnplugged = healthyPixel16Gb.copy(batteryPercent = 10, isCharging = false)
        assertFalse(SystemSafetyGuard.checkCanLoadModel(lowBatUnplugged, 5_000_000_000L, 4096).allowed)
        assertTrue(SystemSafetyGuard.checkCanLoadModel(lowBatUnplugged.copy(isCharging = true), 5_000_000_000L, 4096).allowed)

        // Storage headroom guard enforces 4 GiB OS buffer
        val tightDisk = healthyPixel16Gb.copy(freeStorageBytes = 8L * gib)
        assertFalse(SystemSafetyGuard.checkCanStoreBytes(tightDisk, 5L * gib).allowed)
        assertTrue(SystemSafetyGuard.checkCanStoreBytes(tightDisk, 3L * gib).allowed)
    }

    @Test
    fun catalogCovers8B12B14BAllAbliteratedAndDirectHttpsUrls() {
        val tiers = LocalModelManager.CATALOG.map { it.tier }.toSet()
        assertTrue(ModelTier.TIER_8B in tiers)
        assertTrue(ModelTier.TIER_12B in tiers)
        assertTrue(ModelTier.TIER_14B in tiers)
        for (spec in LocalModelManager.CATALOG) {
            assertTrue("Model ${spec.id} must be abliterated", spec.fileName.contains("abliterated", ignoreCase = true))
            assertTrue("Model ${spec.id} must be GGUF", spec.fileName.endsWith(".gguf"))
            assertTrue("Model ${spec.id} must use HTTPS", spec.downloadUrl.startsWith("https://huggingface.co/"))
        }
    }

    @Test
    fun stripsThinkingTagsCleanly() {
        val raw = "<think>planning step 1\nstep 2</think>\nFinal answer here."
        assertEquals("Final answer here.", LocalInferenceEngine.stripThinkBlocks(raw))
    }
}
