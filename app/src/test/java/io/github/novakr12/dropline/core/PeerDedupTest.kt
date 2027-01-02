package io.github.novakr12.dropline.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/**
 * A device that gets reinstalled comes back with a new TLS fingerprint but the same name, OS and
 * address. Pairing it again must replace the old entry instead of stacking a second one next to it.
 */
class PeerDedupTest {
    private val root = Files.createTempDirectory("dropline-dedup").toFile()

    private val engine = DroplineEngine(
        File(root, "state").apply { mkdirs() },
        "dedup-test",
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

    private fun peer(
        fingerprint: String,
        name: String = "Studio Desktop",
        os: OsKind = OsKind.LINUX,
        lanIp: String? = "192.168.1.50",
        tailscaleIp: String? = null,
    ) = TrustedPeer(
        deviceId = fingerprint.take(16),
        name = name,
        os = os,
        fingerprint = fingerprint,
        lanIp = lanIp,
        tailscaleIp = tailscaleIp,
        magicDns = null,
        port = DroplineConstants.DEFAULT_PORT,
        pairedAtMs = 1_000L,
    )

    @Test
    fun reinstalledPeerReplacesStaleEntry() {
        val before = peer(fingerprint = "aaaa".repeat(16))
        engine.saveTrustedPeer(before, replaceStale = true)
        // The old install was also seen live; both maps must forget it.
        engine.recordDiscoveredPeer(
            deviceId = before.deviceId,
            name = before.name,
            os = before.os,
            fingerprint = before.fingerprint,
            endpoint = PeerEndpoint("192.168.1.50", DroplineConstants.DEFAULT_PORT, LinkKind.LAN),
        )

        val after = peer(fingerprint = "bbbb".repeat(16))
        engine.saveTrustedPeer(after, replaceStale = true)

        val trusted = engine.trustedPeersSnapshot()
        assertEquals(listOf(after.fingerprint), trusted.map { it.fingerprint })
        assertNull(trusted.firstOrNull { it.fingerprint.equals(before.fingerprint, ignoreCase = true) })
        assertNull(engine.peers.value.firstOrNull { it.fingerprint.equals(before.fingerprint, ignoreCase = true) })
        assertNotNull(engine.peers.value.firstOrNull { it.fingerprint.equals(after.fingerprint, ignoreCase = true) })
    }

    @Test
    fun sameNameOnDifferentAddressesKeepsBothPeers() {
        val first = peer(fingerprint = "cccc".repeat(16), lanIp = "192.168.1.50")
        val second = peer(fingerprint = "dddd".repeat(16), lanIp = "192.168.1.60")
        engine.saveTrustedPeer(first, replaceStale = true)
        engine.saveTrustedPeer(second, replaceStale = true)

        assertEquals(
            setOf(first.fingerprint, second.fingerprint),
            engine.trustedPeersSnapshot().map { it.fingerprint }.toSet(),
        )
    }

    @Test
    fun differentNameOrOsIsNotTreatedAsStale() {
        val first = peer(fingerprint = "eeee".repeat(16))
        engine.saveTrustedPeer(first, replaceStale = true)

        val otherOs = peer(fingerprint = "ffff".repeat(16), os = OsKind.WINDOWS)
        engine.saveTrustedPeer(otherOs, replaceStale = true)
        val otherName = peer(fingerprint = "1111".repeat(16), name = "Laptop")
        engine.saveTrustedPeer(otherName, replaceStale = true)

        assertEquals(3, engine.trustedPeersSnapshot().size)
    }

    @Test
    fun defaultSaveKeepsEverything() {
        val before = peer(fingerprint = "2222".repeat(16))
        val after = peer(fingerprint = "3333".repeat(16))
        engine.saveTrustedPeer(before)
        // Without replaceStale (address remembering, plain saves) nothing is pruned.
        engine.saveTrustedPeer(after)
        engine.updateTrustedPeerFromHello(after.fingerprint, JSONObject(), "192.168.1.77")

        assertEquals(
            setOf(before.fingerprint, after.fingerprint),
            engine.trustedPeersSnapshot().map { it.fingerprint }.toSet(),
        )
        assertEquals("192.168.1.77", engine.trustedPeer(after.fingerprint)?.directIp)
    }
}
