package io.github.novakr12.dropline.ui

import io.github.novakr12.dropline.core.DroplineCallbacks
import io.github.novakr12.dropline.core.DroplineEngine
import io.github.novakr12.dropline.core.NetworkIps
import io.github.novakr12.dropline.core.ReceivedFileHandle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Unit tests for the pure logic behind the transfer card's speed/ETA line and its cancel button.
 * No Android Views are touched: [TransferCardController.formatSpeedEta] is called directly.
 */
class TransferCardControllerTest {
    private val root = Files.createTempDirectory("dropline-card").toFile()
    private val engine = DroplineEngine(
        File(root, "engine").apply { mkdirs() },
        "card-test",
        object : DroplineCallbacks {
            override fun createReceivedFile(
                receiveId: Long,
                index: Int,
                relPath: String,
                customTreeUri: String?,
            ): ReceivedFileHandle = throw UnsupportedOperationException()

            override fun onClipboardText(peerName: String, text: String) = Unit
            override fun onOpenUrl(peerName: String, url: String) = Unit
            override fun onNote(peerName: String, text: String) = Unit
            override fun onFileReceived(peerName: String, summary: String, locations: List<String>) = Unit
            override fun onPaired(peerName: String) = Unit
        },
        bindHost = "127.0.0.1",
        portOverride = 0,
        networkIpProvider = { NetworkIps(lanIp = "192.0.2.1", tailscaleIp = null) },
    )

    @After
    fun cleanUp() {
        engine.stop()
        root.deleteRecursively()
    }

    // 1 MiB done in 1 s => exactly 1 MiB/s, so every expectation below stays exact.
    private val oneMiB = 1024L * 1024L

    @Test
    fun formatSpeedEtaIsNullBeforeWarmUp() {
        assertNull(TransferCardController.formatSpeedEta(oneMiB, oneMiB * 4, 0L))
        assertNull(TransferCardController.formatSpeedEta(oneMiB, oneMiB * 4, 349L))
    }

    @Test
    fun formatSpeedEtaIsNullWithoutBytes() {
        assertNull(TransferCardController.formatSpeedEta(0L, oneMiB * 4, 5_000L))
        assertNull(TransferCardController.formatSpeedEta(-1L, oneMiB * 4, 5_000L))
    }

    @Test
    fun formatSpeedEtaIsNullForSubByteRate() {
        // 50 bytes in 100 s => 0.5 B/s, too slow to show anything meaningful.
        assertNull(TransferCardController.formatSpeedEta(50L, oneMiB, 100_000L))
    }

    @Test
    fun formatSpeedEtaShowsSecondsLeft() {
        val result = TransferCardController.formatSpeedEta(oneMiB, oneMiB * 4, 1_000L)
        assertEquals("1.0 MB/s \u00B7 3s left", result)
    }

    @Test
    fun formatSpeedEtaShowsMinutesAndSecondsLeft() {
        val total = oneMiB + 90 * oneMiB
        val result = TransferCardController.formatSpeedEta(oneMiB, total, 1_000L)
        assertEquals("1.0 MB/s \u00B7 1m 30s left", result)
    }

    @Test
    fun formatSpeedEtaShowsHoursAndMinutesLeft() {
        val total = oneMiB + 3660L * oneMiB
        val result = TransferCardController.formatSpeedEta(oneMiB, total, 1_000L)
        assertEquals("1.0 MB/s \u00B7 1h 1m left", result)
    }

    @Test
    fun formatSpeedEtaShowsSpeedOnlyAtOrPastTotal() {
        assertEquals("1.0 MB/s", TransferCardController.formatSpeedEta(oneMiB, oneMiB, 1_000L))
        assertEquals("2.0 MB/s", TransferCardController.formatSpeedEta(2 * oneMiB, oneMiB, 1_000L))
    }

    @Test
    fun cancelTransferUnknownIdReturnsFalse() {
        assertFalse(engine.cancelTransfer("unknown-id"))
    }

    @Test
    fun cancelTransferInvokesRegisteredCancelOnce() {
        var cancelled = 0
        engine.registerTransferCancel("t-1") { cancelled++ }

        assertTrue(engine.cancelTransfer("t-1"))
        assertEquals(1, cancelled)

        engine.unregisterTransferCancel("t-1")
        assertFalse(engine.cancelTransfer("t-1"))
        assertEquals(1, cancelled)
    }
}
