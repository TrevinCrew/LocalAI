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
    fun calibratedSafetyGuardAllowsNormalAndroidStateAndBlocksRealDanger() {
        val gib = 1024L * 1024L * 1024L
        val mib = 1024L * 1024L

        // Normal Android 16 GB Pixel with 2.2 GB availMem (rest in OS cache), Warm+ (SEVERE), 10% battery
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
        // Must NOT false-positive on normal Android cached RAM / warm download / 10% battery
        assertTrue(SystemSafetyGuard.checkCanLoadModel(realisticPixel, 9_000_000_000L, 4096).allowed)
        assertNull(SystemSafetyGuard.checkRuntimeTripReason(realisticPixel))
        // 12 GB free storage easily fits a 9 GB model + 1.5 GB buffer (10.5 GB)
        assertTrue(SystemSafetyGuard.checkCanStoreBytes(realisticPixel, 9L * gib).allowed)

        // Still blocks genuine danger:
        // 1. Extreme 16K context on 14B
        assertFalse(SystemSafetyGuard.checkCanLoadModel(realisticPixel, 9_000_000_000L, 16384).allowed)

        // 2. 14B on an 8 GB phone
        val smallPhone = realisticPixel.copy(totalRamBytes = 8L * gib)
        assertFalse(SystemSafetyGuard.checkCanLoadModel(smallPhone, 8_100_000_000L, 4096).allowed)

        // 3. CRITICAL thermal (level 4+)
        val criticalHot = realisticPixel.copy(
            thermalStatus = PowerManager.THERMAL_STATUS_CRITICAL,
            thermalLabel = "CRITICAL"
        )
        assertFalse(SystemSafetyGuard.checkCanLoadModel(criticalHot, 5_000_000_000L, 4096).allowed)
        assertNotNull(SystemSafetyGuard.checkRuntimeTripReason(criticalHot))

        // 4. Genuine memory starvation (< 512 MiB avail) or Android lowMemory=true
        val starvedRam = realisticPixel.copy(availRamBytes = 400L * mib)
        assertNotNull(SystemSafetyGuard.checkRuntimeTripReason(starvedRam))
        assertFalse(SystemSafetyGuard.checkCanLoadModel(realisticPixel.copy(isLowMemory = true), 5_000_000_000L, 4096).allowed)

        // 5. Critically low unplugged battery (<= 5% load / <= 4% runtime), allowed when charging
        val deadBat = realisticPixel.copy(batteryPercent = 4, isCharging = false)
        assertFalse(SystemSafetyGuard.checkCanLoadModel(deadBat, 5_000_000_000L, 4096).allowed)
        assertNotNull(SystemSafetyGuard.checkRuntimeTripReason(deadBat))
        assertTrue(SystemSafetyGuard.checkCanLoadModel(deadBat.copy(isCharging = true), 5_000_000_000L, 4096).allowed)

        // 6. Disk below 1.5 GiB safety buffer
        val tightDisk = realisticPixel.copy(freeStorageBytes = 6L * gib)
        assertFalse(SystemSafetyGuard.checkCanStoreBytes(tightDisk, 5L * gib).allowed)
        assertTrue(SystemSafetyGuard.checkCanStoreBytes(tightDisk, 4L * gib).allowed)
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
