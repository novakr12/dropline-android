package io.github.novakr12.dropline

import io.github.novakr12.dropline.core.DeviceIdentity
import io.github.novakr12.dropline.core.DiscoveredPeer
import io.github.novakr12.dropline.core.DroplineCallbacks
import io.github.novakr12.dropline.core.DroplineEngine
import io.github.novakr12.dropline.core.DroplineProtocol
import io.github.novakr12.dropline.core.DroplineTls
import io.github.novakr12.dropline.core.LinkKind
import io.github.novakr12.dropline.core.OsKind
import io.github.novakr12.dropline.core.OutgoingFile
import io.github.novakr12.dropline.core.PairingInfo
import io.github.novakr12.dropline.core.PeerEndpoint
import io.github.novakr12.dropline.core.PeerStorage
import io.github.novakr12.dropline.core.PendingKind
import io.github.novakr12.dropline.core.ReceivedFileHandle
import io.github.novakr12.dropline.core.TrustedPeer
import io.github.novakr12.dropline.core.choosePeer
import io.github.novakr12.dropline.core.clipTargets
import io.github.novakr12.dropline.core.parseHostPort
import io.github.novakr12.dropline.core.previewLine
import io.github.novakr12.dropline.core.sanitizeRelPath
import io.github.novakr12.dropline.core.selectBestNetworkIps
import io.github.novakr12.dropline.core.sha256Hex
import io.github.novakr12.dropline.core.validateOpenUrl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class ProtocolAndIdentityTest {

    @Test
    fun sasAndCommitmentMatchRust() {
        val (a, b) = "a".repeat(64) to "b".repeat(64)
        val (na, nb) = "1".repeat(64) to "2".repeat(64)
        assertEquals("334 547", DeviceIdentity.sasCode(a, b, na, nb))
        assertEquals(
            "2e386a4fd99039961e24df2dd4bf98bea01efcc121adc156b2294ce31088d074",
            DeviceIdentity.pairCommitment(a, b, na),
        )
    }

    @Test
    fun messagesMatchTheSamplesSharedWithDesktop() {
        val text = checkNotNull(javaClass.getResource("/protocol-samples.json")).readText()
        val samples = JSONArray(text).let { all -> List(all.length()) { all.getJSONObject(it) } }
        for (sample in samples) {
            val message = rebuild(sample)
            if (message == null) {
                assertTrue(sample.getString("type") in setOf("ping", "pong"))
            } else {
                assertEquals(plain(sample), plain(message))
            }
        }
    }

    private fun plain(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { plain(value.get(it)) }
        is JSONArray -> List(value.length()) { plain(value.get(it)) }
        is Number -> value.toLong()
        JSONObject.NULL -> null
        else -> value
    }

    private fun rebuild(m: JSONObject): JSONObject? {
        fun text(key: String) = DroplineProtocol.optNonEmpty(m, key)
        fun os() = OsKind.parse(m.getString("os"))
        val p = DroplineProtocol
        return when (m.getString("type")) {
            "hello" -> p.hello(
                m.getString("device_id"), m.getString("name"), os(), m.getInt("port"),
                text("lan_ip"), text("tailscale_ip"), text("magic_dns"),
            )
            "pair_request" -> p.pairRequest(
                m.getString("name"), os(), m.getInt("port"),
                text("lan_ip"), text("tailscale_ip"), text("magic_dns"), m.getString("commitment"),
            )
            "pair_nonce" -> p.pairNonce(m.getString("nonce"))
            "pair_response" -> p.pairResponse(
                m.getBoolean("accepted"), m.getString("name"), os(), m.getInt("port"),
                text("lan_ip"), text("tailscale_ip"), text("magic_dns"), text("reason"),
            )
            "file_offer" -> p.fileOffer(
                m.getString("transfer_id"), p.parseFileList(m.getJSONArray("files")), m.getLong("total_bytes"),
            )
            "file_accept" -> p.fileAccept(m.getString("transfer_id"), m.getBoolean("accepted"), text("reason"))
            "file_complete" -> p.fileComplete(
                m.getString("transfer_id"), m.getBoolean("ok"),
                m.getJSONArray("saved_paths").let { paths -> List(paths.length()) { paths.getString(it) } },
                text("reason"),
            )
            "clipboard_push" -> p.clipboardPush(m.getString("kind"), m.getLong("size"), m.getString("sha256"))
            "open_url" -> p.openUrl(m.getString("url"))
            "note_push" -> p.notePush(m.getString("text"))
            "ack" -> p.ack(m.getBoolean("ok"), text("reason"))
            else -> null
        }
    }

    @Test
    fun pairingUriRoundTrips() {
        val info = PairingInfo(
            name = "Fedora Desktop",
            fingerprint = "a".repeat(64),
            port = 42420,
            lanIp = "192.168.1.42",
            tailscaleIp = "100.107.170.65",
            magicDns = "desktop.tail1234.ts.net",
        )
        val uri = info.toUri()
        assertTrue(uri.startsWith("dropline://pair?"))
        assertEquals(info, PairingInfo.fromUri(uri))
    }

    @Test
    fun sanitizeRelPathBlocksTraversal() {
        assertNull(sanitizeRelPath("../etc/passwd"))
        assertNull(sanitizeRelPath("a/../../b"))
        assertNull(sanitizeRelPath("/abs/path.txt"))
        assertEquals("C_/Windows/system32", sanitizeRelPath("C:\\Windows\\system32"))
        assertEquals("Re_ Invoice.pdf", sanitizeRelPath("Re: Invoice.pdf"))
        assertNull(sanitizeRelPath("foo\u0000bar"))
        assertNull(sanitizeRelPath(""))
        assertEquals("docs/report.pdf", sanitizeRelPath("docs/report.pdf"))
        assertEquals("notes/todo.txt", sanitizeRelPath("notes\\todo.txt"))
    }

    @Test
    fun sanitizeRelPathDropsTrailingDotsAndSpacesAndRefusesDeviceNames() {
        assertEquals("docs/report.pdf", sanitizeRelPath("docs/report.pdf..."))
        assertEquals("holiday.jpg", sanitizeRelPath("holiday.jpg  "))
        assertEquals("a/b.txt", sanitizeRelPath("a./b.txt."))
        assertNull(sanitizeRelPath("docs/..."))
        assertNull(sanitizeRelPath("docs/ . "))
        assertNull(sanitizeRelPath("a/.. /b"))
        assertNull(sanitizeRelPath("a\\..\\b"))
        for (reserved in listOf("CON", "con.txt", "PRN", "AUX.log", "NUL", "COM1", "com9.tar.gz", "LPT1", "lpt9")) {
            assertNull(reserved, sanitizeRelPath(reserved))
            assertNull(reserved, sanitizeRelPath("docs/$reserved"))
            assertNull("$reserved.", sanitizeRelPath("$reserved."))
        }
        assertEquals("console.txt", sanitizeRelPath("console.txt"))
        assertEquals("com10.txt", sanitizeRelPath("com10.txt"))
    }

    @Test
    fun previewSkipsBlankSpaceBeforeTheText() {
        assertEquals("hello", previewLine("\n\n   \n  hello\nworld", 64))
        assertEquals("", previewLine("  \n ", 64))
        assertEquals("a".repeat(64), previewLine("a".repeat(70), 64))
    }

    @Test
    fun validateOpenUrlEnforcesHttpSchemes() {
        assertNotNull(validateOpenUrl("https://example.com/a?b=1"))
        assertNotNull(validateOpenUrl("http://localhost:3000"))
        assertNull(validateOpenUrl("javascript:alert(1)"))
        assertNull(validateOpenUrl("file:///etc/passwd"))
        assertNull(validateOpenUrl("https://example.com\nfoo"))
    }

    @Test
    fun parseHostPortHandlesIpv4Ipv6AndInvalid() {
        assertEquals("192.168.1.5" to 5000, parseHostPort("192.168.1.5:5000"))
        assertEquals("desktop.local" to 42420, parseHostPort("desktop.local"))
        assertEquals("::1" to 5555, parseHostPort("[::1]:5555"))
        assertEquals("fe80::1" to 42420, parseHostPort("[fe80::1]"))
        assertNull(parseHostPort(""))
        assertNull(parseHostPort("[::1"))
        assertNull(parseHostPort("[::1]:99999"))
    }

    @Test
    fun selectBestNetworkIps_ignoresVpnAndCellularAndPicksWifiAndTailscale() {
        val mixed = listOf(
            "tun0" to "10.64.0.5",
            "wg0" to "10.8.0.2",
            "rmnet_data0" to "10.123.45.67",
            "tailscale0" to "100.107.170.65",
            "wlan0" to "192.168.1.55",
        )
        val picked = selectBestNetworkIps(mixed)
        assertEquals("192.168.1.55", picked.lanIp)
        assertEquals("100.107.170.65", picked.tailscaleIp)

        val onlyVpn = listOf(
            "tun0" to "10.64.0.5",
            "rmnet_data1" to "10.10.10.10",
            "tun1" to "100.64.0.1",
        )
        val vpnPicked = selectBestNetworkIps(onlyVpn)
        assertNull(vpnPicked.lanIp)
        assertEquals("100.64.0.1", vpnPicked.tailscaleIp)
    }

    @Test
    fun carrierAddressesAreNotTailscale() {
        val cellular = listOf("rmnet_data0" to "100.72.3.4", "ccmni1" to "100.80.1.2")
        assertNull(selectBestNetworkIps(cellular).tailscaleIp)
        assertEquals("100.107.170.65", selectBestNetworkIps(cellular + ("tun0" to "100.107.170.65")).tailscaleIp)
    }

    @Test
    fun deeplyNestedMessagesAreRefusedBeforeParsing() {
        fun read(json: String): JSONObject {
            val framed = ByteArrayOutputStream()
            val bytes = json.toByteArray()
            DataOutputStream(framed).run { writeInt(bytes.size); write(bytes) }
            return DroplineProtocol.readEnvelope(framed.toByteArray().inputStream())
        }
        val deep = "[".repeat(60_000)
        // Android's parser also takes comments, single quotes and bare words, which can hide brackets.
        for (json in listOf("""{"a":$deep""", """{/*"*/"a":$deep""", """{'"':$deep""", """{a":$deep""", "{#\"\n\"a\":$deep")) {
            assertThrows(IllegalArgumentException::class.java) { read(json) }
        }

        val text = "$deep \\ \" ' # // {"
        assertEquals(text, read(DroplineProtocol.notePush(text).toString()).getString("text"))
    }

    @Test
    fun peerStorageRoundTripsConfigAndPeers() {
        val dir = Files.createTempDirectory("dropline-store").toFile()
        try {
            val storage = PeerStorage(dir)
            val cfg = storage.loadConfig("Pixel").copy(
                deviceName = "My Phone",
                port = 43430,
                autoAcceptPaired = false,
                receiveInBackground = false,
                checkForUpdates = false,
            )
            storage.saveConfig(cfg)
            assertEquals(cfg, storage.loadConfig("Fallback"))

            val peer = TrustedPeer(
                deviceId = "0123456789abcdef",
                name = "Fedora",
                os = OsKind.LINUX,
                fingerprint = "a".repeat(64),
                lanIp = "192.168.1.109",
                tailscaleIp = "100.107.170.65",
                magicDns = "fedora.ts.net",
                port = 42420,
                pairedAtMs = 12345L,
            )
            storage.savePeers(listOf(peer))
            assertEquals(listOf(peer), storage.loadPeers())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun endToEndMutualTlsPairTransferNoteAndRejectUntrusted() = runBlocking {
        val dirA = Files.createTempDirectory("dropline-a").toFile()
        val dirB = Files.createTempDirectory("dropline-b").toFile()
        val dirC = Files.createTempDirectory("dropline-c").toFile()
        val dlB = File(dirB, "downloads").apply { mkdirs() }

        val noteReceived = CompletableDeferred<String>()
        val clipReceived = CompletableDeferred<String>()
        val callbacksB = object : DroplineCallbacks {
            override fun createReceivedFile(
                receiveId: Long,
                index: Int,
                relPath: String,
                customTreeUri: String?,
            ): ReceivedFileHandle {
                val part = File(dlB, ".$receiveId-$index.part")
                val target = File(dlB, relPath)
                return object : ReceivedFileHandle {
                    override val output: OutputStream = FileOutputStream(part)
                    override val location: String = target.absolutePath
                    override fun commit() {
                        target.parentFile?.mkdirs()
                        if (!part.renameTo(target)) {
                            part.copyTo(target, overwrite = true)
                            part.delete()
                        }
                    }

                    override fun abort() {
                        part.delete()
                    }
                }
            }

            override fun onClipboardText(peerName: String, text: String) {
                clipReceived.complete(text)
            }
            override fun onOpenUrl(peerName: String, url: String) {}
            override fun onNote(peerName: String, text: String) {
                noteReceived.complete(text)
            }

            override fun onFileReceived(peerName: String, summary: String, locations: List<String>) {}
            override fun onPaired(peerName: String) {}
        }

        val noopCallbacks = object : DroplineCallbacks {
            override fun createReceivedFile(
                receiveId: Long,
                index: Int,
                relPath: String,
                customTreeUri: String?,
            ): ReceivedFileHandle {
                throw UnsupportedOperationException()
            }

            override fun onClipboardText(peerName: String, text: String) {}
            override fun onOpenUrl(peerName: String, url: String) {}
            override fun onNote(peerName: String, text: String) {}
            override fun onFileReceived(peerName: String, summary: String, locations: List<String>) {}
            override fun onPaired(peerName: String) {}
        }

        val nodeA = DroplineEngine(dirA, "Phone-A", noopCallbacks, bindHost = "127.0.0.1", portOverride = 0)
        val nodeB = DroplineEngine(dirB, "Desktop-B", callbacksB, bindHost = "127.0.0.1", portOverride = 0)
        val nodeC = DroplineEngine(dirC, "Stranger-C", noopCallbacks, bindHost = "127.0.0.1", portOverride = 0)

        try {
            nodeA.start()
            nodeB.start()
            nodeC.start()

            val sasBDeferred = CompletableDeferred<String>()
            val acceptJob = launch {
                val reqs = nodeB.pending.first { it.isNotEmpty() }
                val req = reqs.first()
                assertTrue(req.kind is PendingKind.Pair)
                sasBDeferred.complete(req.sasCode)
                nodeB.respondRequest(req.id, true)
            }

            val confirmJob = launch {
                val req = nodeA.pending.first { it.isNotEmpty() }.first()
                assertTrue(req.kind is PendingKind.ConfirmPair)
                assertEquals(sasBDeferred.await(), req.sasCode)
                nodeA.respondRequest(req.id, true)
            }

            val (paired, sasA) = nodeA.pairTarget("127.0.0.1:${nodeB.listeningPort}")
            val sasB = withTimeout(5_000L) { sasBDeferred.await() }
            acceptJob.join()
            confirmJob.join()
            assertEquals(sasA, sasB)
            assertEquals(nodeB.identity.fingerprint, paired.fingerprint)

            // Send text file + 160 KiB binary file spanning multiple 64 KiB chunks.
            val textBytes = "dropline android payload".toByteArray(StandardCharsets.UTF_8)
            val binBytes = ByteArray(160 * 1024) { i -> (i % 251).toByte() }

            val saved = nodeA.sendFiles(
                nodeB.identity.fingerprint,
                listOf(
                    OutgoingFile("hello.txt") { ByteArrayInputStream(textBytes) },
                    OutgoingFile("blob.bin") { ByteArrayInputStream(binBytes) },
                ),
            )
            assertEquals(2, saved.size)
            assertArrayEquals(textBytes, File(saved[0]).readBytes())
            assertArrayEquals(binBytes, File(saved[1]).readBytes())

            val broken = OutgoingFile("x.txt") { throw IllegalStateException("cannot read") }
            assertTrue(runCatching { nodeA.sendFiles(nodeB.identity.fingerprint, listOf(broken)) }.isFailure)
            assertTrue(nodeA.transfer.value!!.finished)
            assertEquals("cannot read", nodeA.transfer.value!!.error)

            val many = List(1000) { i -> OutgoingFile("many-$i.txt") { ByteArrayInputStream("$i".toByteArray()) } }
            assertEquals(1000, nodeA.sendFiles(nodeB.identity.fingerprint, many).size)

            val clip = "late clock".toByteArray(StandardCharsets.UTF_8)
            val epTrusted = listOf(PeerEndpoint("127.0.0.1", nodeB.listeningPort, LinkKind.DIRECT))
            DroplineTls.connectToEndpoints(epTrusted, DroplineTls.createSslContext(nodeA.identity)).first.use {
                DroplineProtocol.writeEnvelope(
                    it.outputStream,
                    DroplineProtocol.clipboardPush("text", clip.size.toLong(), sha256Hex(clip)).put("copied_at_ms", 1L),
                )
                it.outputStream.write(clip)
                it.outputStream.flush()
                assertTrue(DroplineProtocol.readEnvelope(it.inputStream).optBoolean("ok"))
            }
            assertEquals("late clock", withTimeout(5_000L) { clipReceived.await() })

            // Send note A -> B.
            nodeA.sendNote(nodeB.identity.fingerprint, "hello from android")
            assertEquals("hello from android", withTimeout(5_000L) { noteReceived.await() })

            // Untrusted node C attempts clipboard_push and open_url -> rejected.
            val ctxC = DroplineTls.createSslContext(nodeC.identity)
            val epB = listOf(PeerEndpoint("127.0.0.1", nodeB.listeningPort, LinkKind.DIRECT))

            val (sock1, _, _) = DroplineTls.connectToEndpoints(epB, ctxC)
            sock1.use {
                val evil = "evil".toByteArray(StandardCharsets.UTF_8)
                DroplineProtocol.writeEnvelope(
                    it.outputStream,
                    DroplineProtocol.clipboardPush("text", evil.size.toLong(), sha256Hex(evil)),
                )
                val ack = DroplineProtocol.readEnvelope(it.inputStream)
                assertEquals("ack", ack.optString("type"))
                assertFalse(ack.optBoolean("ok", true))
            }

            val (sock2, _, _) = DroplineTls.connectToEndpoints(epB, ctxC)
            sock2.use {
                DroplineProtocol.writeEnvelope(it.outputStream, DroplineProtocol.openUrl("https://example.com"))
                val ack = DroplineProtocol.readEnvelope(it.inputStream)
                assertEquals("ack", ack.optString("type"))
                assertFalse(ack.optBoolean("ok", true))
            }
        } finally {
            nodeA.stop()
            nodeB.stop()
            nodeC.stop()
            dirA.deleteRecursively()
            dirB.deleteRecursively()
            dirC.deleteRecursively()
        }
    }

    @Test
    fun onlyPairedDevicesAreChosenAutomatically() {
        fun peer(fp: String, paired: Boolean, online: Boolean) =
            DiscoveredPeer(fp, fp, OsKind.LINUX, fp, emptyList(), paired, online, 0L)
        val stranger = peer("stranger", paired = false, online = true)
        val offline = peer("mine", paired = true, online = false)
        val online = peer("mine", paired = true, online = true)
        val other = peer("other", paired = true, online = true)
        val otherOffline = peer("other", paired = true, online = false)

        assertNull(choosePeer(listOf(stranger), null, false))
        assertEquals("mine", choosePeer(listOf(stranger, offline), null, false))
        assertEquals("stranger", choosePeer(listOf(stranger, offline), "stranger", true))
        assertEquals("mine", choosePeer(listOf(stranger, offline), "stranger", false))
        assertEquals("other", choosePeer(listOf(online, other), "other", false))
        assertEquals("mine", choosePeer(listOf(online, otherOffline), "other", false))
        assertEquals("other", choosePeer(listOf(online, otherOffline), "other", true))
        assertEquals("mine", choosePeer(listOf(online), "gone", true))
    }

    @Test
    fun clipsGoToOnlineDevicesFirst() {
        fun peer(fp: String, paired: Boolean, online: Boolean) =
            DiscoveredPeer(fp, fp, OsKind.LINUX, fp, emptyList(), paired, online, 0L)
        val stranger = peer("stranger", paired = false, online = true)
        val mineOffline = peer("mine-offline", paired = true, online = false)
        val mineOnline = peer("mine-online", paired = true, online = true)
        val otherOnline = peer("other-online", paired = true, online = true)
        val otherOffline = peer("other-offline", paired = true, online = false)

        assertTrue(clipTargets(listOf(stranger)).isEmpty())
        assertEquals(
            listOf("mine-online", "other-online"),
            clipTargets(listOf(stranger, mineOffline, mineOnline, otherOnline)).map { it.fingerprint },
        )
        assertEquals(
            listOf("mine-online"),
            clipTargets(listOf(mineOnline, mineOffline)).map { it.fingerprint },
        )
        assertEquals(
            listOf("mine-offline", "other-offline"),
            clipTargets(listOf(mineOffline, otherOffline)).map { it.fingerprint },
        )
    }
}
