package io.github.novakr12.dropline

import io.github.novakr12.dropline.core.ActivityKind
import io.github.novakr12.dropline.core.AppConfig
import io.github.novakr12.dropline.core.BackupItem
import io.github.novakr12.dropline.core.Batch
import io.github.novakr12.dropline.core.CAMERA_FOLDER
import io.github.novakr12.dropline.core.DroplineCallbacks
import io.github.novakr12.dropline.core.DroplineConstants
import io.github.novakr12.dropline.core.DroplineEngine
import io.github.novakr12.dropline.core.DroplineProtocol
import io.github.novakr12.dropline.core.DroplineTls
import io.github.novakr12.dropline.core.FileMeta
import io.github.novakr12.dropline.core.LinkKind
import io.github.novakr12.dropline.core.NetworkIps
import io.github.novakr12.dropline.core.OsKind
import io.github.novakr12.dropline.core.OutgoingFile
import io.github.novakr12.dropline.core.PeerEndpoint
import io.github.novakr12.dropline.core.PeerStorage
import io.github.novakr12.dropline.core.PendingKind
import io.github.novakr12.dropline.core.PhotoBackup
import io.github.novakr12.dropline.core.ReceivedFileHandle
import io.github.novakr12.dropline.core.StoppedException
import io.github.novakr12.dropline.core.photoFolder
import io.github.novakr12.dropline.core.removeAbandonedParts
import io.github.novakr12.dropline.core.reserveFile
import io.github.novakr12.dropline.core.sha256Hex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.conscrypt.Conscrypt
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.Security
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

class TransferTest {
    private val root = Files.createTempDirectory("dropline-transfer").toFile()
    private val downloads = File(root, "downloads").apply { mkdirs() }
    private val sender = engine("sender") { throw UnsupportedOperationException() }
    private var openOutput: (File) -> OutputStream = { FileOutputStream(it) }
    private val receiver = engine("receiver") { openOutput(it) }

    private fun engine(
        name: String,
        port: Int = 0,
        host: String = "127.0.0.1",
        stallTimeoutMs: Long = 30_000L,
        confirmTimeoutMs: Long = 65_000L,
        open: (File) -> OutputStream,
    ) = DroplineEngine(
        File(root, name).apply { mkdirs() },
        name,
        object : DroplineCallbacks {
            override fun createReceivedFile(
                receiveId: Long,
                index: Int,
                relPath: String,
                customTreeUri: String?,
            ): ReceivedFileHandle {
                val part = File(downloads, ".$receiveId-$index.part")
                return object : ReceivedFileHandle {
                    override val output = open(part)
                    override val location = File(downloads, relPath).absolutePath
                    override fun commit() {
                        check(part.renameTo(File(location)))
                    }

                    override fun abort() {
                        part.delete()
                    }
                }
            }

            override fun onClipboardText(peerName: String, text: String) = Unit
            override fun onOpenUrl(peerName: String, url: String) = Unit
            override fun onNote(peerName: String, text: String) = Unit
            override fun onFileReceived(peerName: String, summary: String, locations: List<String>) = Unit
            override fun onPaired(peerName: String) = Unit
        },
        bindHost = host,
        portOverride = port,
        networkIpProvider = { NetworkIps(lanIp = "192.0.2.1", tailscaleIp = null) },
        stallTimeoutMs = stallTimeoutMs,
        confirmTimeoutMs = confirmTimeoutMs,
    )

    @After
    fun cleanUp() {
        sender.stop()
        receiver.stop()
        root.deleteRecursively()
    }

    private suspend fun CoroutineScope.pair() {
        sender.start()
        receiver.start()
        val approvals = listOf(sender, receiver).map { node ->
            launch { node.respondRequest(node.pending.first { it.isNotEmpty() }.first().id, true) }
        }
        sender.pairTarget("127.0.0.1:${receiver.listeningPort}")
        approvals.forEach { it.join() }
    }

    private fun offer(transferId: String, name: String, bytes: ByteArray): SSLSocket {
        val endpoint = listOf(PeerEndpoint("127.0.0.1", receiver.listeningPort, LinkKind.DIRECT))
        val socket = DroplineTls.connectToEndpoints(endpoint, DroplineTls.createSslContext(sender.identity)).first
        val meta = FileMeta(name, bytes.size.toLong(), sha256Hex(bytes))
        DroplineProtocol.writeEnvelope(socket.outputStream, DroplineProtocol.fileOffer(transferId, listOf(meta), meta.size))
        assertTrue(DroplineProtocol.readEnvelope(socket.inputStream).getBoolean("accepted"))
        return socket
    }

    private suspend fun receiverError(): String = withTimeout(10_000L) {
        val result = receiver.transfer.first { it?.finished == true }
        requireNotNull(result?.error)
    }

    @Test
    fun cutConnectionIsReportedAndLeavesNothingBehind() = runBlocking {
        pair()
        val bytes = ByteArray(1024 * 1024) { (it % 251).toByte() }
        offer("cut", "movie.mkv", bytes).use {
            it.outputStream.write(bytes, 0, bytes.size / 2)
            it.outputStream.flush()
        }

        assertNotNull(receiverError())
        assertEquals(emptyList<String>(), downloads.list()!!.toList())
    }

    @Test
    fun unreachableDeviceIsNoticedBeforeFilesAreRead() = runBlocking {
        pair()
        receiver.stop()
        var opened = false
        val file = OutgoingFile("movie.mkv") {
            opened = true
            ByteArrayInputStream(ByteArray(10))
        }

        val result = runCatching { sender.sendFiles(receiver.identity.fingerprint, listOf(file)) }

        assertTrue(result.isFailure)
        assertEquals(false, opened)
    }

    @Test
    fun transfersWithTheSameIdDoNotShareATemporaryFile() = runBlocking {
        pair()
        val contents = listOf(ByteArray(600_000) { (it % 251).toByte() }, ByteArray(600_000) { 7 })
        val sockets = contents.mapIndexed { i, bytes ->
            offer("same", "clip-$i.mp4", bytes).also { it.outputStream.write(bytes, 0, 300_000) }
        }

        for ((socket, bytes) in sockets.zip(contents)) {
            socket.use {
                it.outputStream.write(bytes, 300_000, 300_000)
                val done = DroplineProtocol.readEnvelope(it.inputStream)
                assertTrue(done.toString(), done.getBoolean("ok"))
                assertArrayEquals(bytes, File(done.getJSONArray("saved_paths").getString(0)).readBytes())
            }
        }
    }

    @Test
    fun senderIsToldWhyTheReceiverCouldNotSave() = runBlocking {
        for (failure in listOf("createFile", "write")) {
            openOutput = { file ->
                if (failure == "createFile") throw IOException("No space left ($failure)")
                object : OutputStream() {
                    private val real = FileOutputStream(file)
                    override fun write(b: Int) = throw IOException("No space left ($failure)")
                    override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("No space left ($failure)")
                    override fun close() = real.close()
                }
            }
            if (receiver.listeningPort == 0 || sender.trustedPeersSnapshot().isEmpty()) pair()
            receiver.clearTransfer()
            val large = OutgoingFile("large.bin") { ByteArrayInputStream(ByteArray(32 * 1024 * 1024)) }

            val error = runCatching { sender.sendFiles(receiver.identity.fingerprint, listOf(large)) }.exceptionOrNull()

            assertEquals("No space left ($failure)", error?.message)
            assertEquals("No space left ($failure)", receiverError())
            assertEquals(emptyList<String>(), downloads.list()!!.toList())
        }
    }

    @Test
    fun simultaneousFilesWithTheSameNameGetTheirOwnNames() {
        val names = List(3) { reserveFile(downloads, "photo.jpg").name } + reserveFile(downloads, ".hidden").name

        assertEquals(listOf("photo.jpg", "photo (2).jpg", "photo (3).jpg", ".hidden"), names)
    }

    @Test
    fun onlyLeftoverPartsAreRemovedAtStartup() {
        for (name in listOf(".12-0.part", "movie.part", ".notes.part", "photo.jpg")) File(downloads, name).writeText("x")

        removeAbandonedParts(downloads)

        assertEquals(setOf("movie.part", ".notes.part", "photo.jpg"), downloads.list()!!.toSet())
    }

    @Test
    fun aBusyDeviceSaysSo() = runBlocking {
        sender.start()
        receiver.start()
        val target = "127.0.0.1:${receiver.listeningPort}"
        val first = launch(Dispatchers.IO) { runCatching { sender.pairTarget(target) } }
        val request = receiver.pending.first { it.isNotEmpty() }.first()

        val second = runCatching { sender.pairTarget(target) }
        receiver.respondRequest(request.id, false)
        first.join()
        assertEquals("busy with other pairing requests", second.exceptionOrNull()?.message)
    }

    @Test
    fun pairingAgainStillAsksTheOtherDevice() = runBlocking {
        pair()
        sender.unpair(receiver.identity.fingerprint)
        val confirm = launch {
            sender.respondRequest(sender.pending.first { it.isNotEmpty() }.first().id, true)
        }
        val decline = launch {
            receiver.respondRequest(receiver.pending.first { it.isNotEmpty() }.first().id, false)
        }

        val again = runCatching { sender.pairTarget("127.0.0.1:${receiver.listeningPort}") }
        confirm.cancel()
        decline.cancel()
        assertEquals("pairing declined", again.exceptionOrNull()?.message)
        assertTrue(sender.trustedPeersSnapshot().isEmpty())
    }

    @Test
    fun unpairingADeviceCutsOffItsAccess() = runBlocking {
        pair()
        receiver.unpair(sender.identity.fingerprint)

        assertTrue(runCatching { sender.sendNote(receiver.identity.fingerprint, "still there?") }.isFailure)
        assertTrue(receiver.trustedPeersSnapshot().isEmpty())
    }

    private fun ask(from: DroplineEngine, message: JSONObject, body: ByteArray = ByteArray(0)): String {
        val endpoint = listOf(PeerEndpoint("127.0.0.1", receiver.listeningPort, LinkKind.DIRECT))
        return DroplineTls.connectToEndpoints(endpoint, DroplineTls.createSslContext(from.identity)).first.use {
            DroplineProtocol.writeEnvelope(it.outputStream, message)
            it.outputStream.write(body)
            it.outputStream.flush()
            val reply = DroplineProtocol.readEnvelope(it.inputStream)
            DroplineProtocol.optNonEmpty(reply, "reason") ?: if (reply.optBoolean("ok")) "ok" else reply.getString("type")
        }
    }

    @Test
    fun everyMessageGetsItsOwnReply() = runBlocking {
        pair()
        val stranger = engine("stranger") { FileOutputStream(it) }
        val text = "copied".toByteArray()
        val clip = DroplineProtocol.clipboardPush("text", text.size.toLong(), sha256Hex(text))
        val damaged = DroplineProtocol.clipboardPush("text", text.size.toLong(), sha256Hex(ByteArray(1)))
        val image = DroplineProtocol.clipboardPush("image_png", text.size.toLong(), sha256Hex(text))
        val link = DroplineProtocol.openUrl("https://example.com")
        val note = DroplineProtocol.notePush("hi")

        assertEquals("pong", ask(stranger, JSONObject().put("type", "ping")))
        assertEquals("hello", ask(stranger, JSONObject().put("type", "hello")))
        assertEquals("update Dropline on this device to pair", ask(stranger, JSONObject().put("type", "pair_request")))
        for (message in listOf(clip, link, note)) assertEquals("untrusted peer", ask(stranger, message))
        assertEquals("invalid size", ask(sender, DroplineProtocol.clipboardPush("text", -1L, "")))
        assertEquals("SHA-256 mismatch", ask(sender, damaged, text))
        assertEquals("image clipboard not yet supported", ask(sender, image, text))
        assertEquals("invalid URL", ask(sender, DroplineProtocol.openUrl("file:///etc/passwd")))
        val largest = ByteArray(DroplineConstants.MAX_STORED_CLIPBOARD_BYTES / 2) { 'a'.code.toByte() }
        for ((body, answer) in listOf(largest to "ok", largest + 'a'.code.toByte() to "text too large for the phone clipboard")) {
            val push = DroplineProtocol.clipboardPush("text", body.size.toLong(), sha256Hex(body))
            assertEquals(answer, ask(sender, push, body))
        }
        repeat(2) { assertEquals("ok", ask(sender, clip, text)) }
        assertEquals(2, receiver.activity.value.count { it.summary == "copied" })
        assertEquals("ok", ask(sender, link))
        assertEquals("ok", ask(sender, note))
        assertEquals(
            listOf("hi", "https://example.com", "copied"),
            receiver.activity.value.take(3).map { it.summary },
        )

        val refusal = launch { receiver.respondRequest(receiver.pending.first { it.isNotEmpty() }.first().id, false) }
        val offer = DroplineProtocol.fileOffer("id", listOf(FileMeta("a.txt", 1L, "")), 1L)
        assertEquals("declined", withContext(Dispatchers.IO) { ask(stranger, offer) })
        refusal.join()
    }

    @Test
    fun addressThatWorkedIsKeptWhenTheHomeAddressIsUnreachable() = runBlocking {
        val phone = engine("vpn-phone", host = "127.0.0.2") { FileOutputStream(it) }
        val desktop = engine("vpn-desktop", host = "127.0.0.2") { FileOutputStream(it) }
        try {
            phone.start()
            desktop.start()
            val approvals = listOf(phone, desktop).map { node ->
                launch { node.respondRequest(node.pending.first { it.isNotEmpty() }.first().id, true) }
            }
            phone.pairTarget("127.0.0.2:${desktop.listeningPort}")
            approvals.forEach { it.join() }

            val restarted = engine("vpn-phone") { FileOutputStream(it) }
            restarted.sendNote(desktop.identity.fingerprint, "over the VPN")
            restarted.probeTrustedPeers()
            assertTrue(restarted.peers.value.single().online)
            val saved = PeerStorage(File(root, "vpn-desktop")).loadPeers().single()
            assertEquals(listOf("192.0.2.1", "127.0.0.1"), saved.endpoints().map { it.host })
        } finally {
            phone.stop()
            desktop.stop()
        }
    }

    private fun failingInput() = object : InputStream() {
        override fun read(): Int = throw IOException("gone")
        override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("gone")
    }

    @Test
    fun backupContinuesWhereItStoppedAndSkipsUnreadablePhotos() = runBlocking {
        pair()
        val opened = mutableListOf<String>()
        val brokenAfterHashing = BackupItem(key = "broken.jpg", relPath = "broken.jpg") {
            opened += "broken.jpg"
            if (opened.count { it == "broken.jpg" } == 1) "xx".byteInputStream() else failingInput()
        }
        val items = listOf("a.jpg", "deleted.jpg", "b.jpg", "c.mp4").map { name ->
            BackupItem(key = name, relPath = name) {
                opened += name
                if (name == "deleted.jpg") throw IOException("gone")
                ByteArrayInputStream(name.toByteArray())
            }
        } + brokenAfterHashing
        val computer = receiver.identity.fingerprint
        val dir = File(root, "sender")

        var checks = 0
        val first = PhotoBackup(sender, dir).run(computer, { items }) { if (++checks > 3) "no Wi-Fi" else null }
        assertEquals("2 of 5 backed up. Stopped: no Wi-Fi", first)

        opened.clear()
        val second = PhotoBackup(sender, dir).run(computer, { items }) { null }
        assertEquals("3 of 5 backed up. 2 could not be read.", second)
        assertEquals(setOf("deleted.jpg", "c.mp4", "broken.jpg"), opened.toSet())
        assertEquals(setOf("a.jpg", "b.jpg", "c.mp4"), downloads.list { _, name -> !name.endsWith(".part") }!!.toSet())

        receiver.stop()
        val offline = PhotoBackup(sender, dir, retryDelayMs = 1L)
        assertEquals("Nothing new. All 1 already sent.", offline.run(computer, { items.take(1) }) { null })
        val third = offline.run(computer, { items.filter { it.key == "c.mp4" } + BackupItem("new", "new.jpg") { "x".byteInputStream() } }) { null }
        assertEquals("1 of 2 backed up. Stopped: can't reach the computer", third)
        assertEquals(false, offline.state.value!!.running)

        offline.forget(computer)
        assertEquals("0 of 1 backed up. Stopped: can't reach the computer", offline.run(computer, { items.take(1) }) { null })
    }

    @Test
    fun stoppedReceiverTakesNoConnections() {
        val context = DroplineTls.createSslContext(sender.identity)
        val taken = (1..300).count {
            receiver.start()
            val endpoint = PeerEndpoint("127.0.0.1", receiver.listeningPort, LinkKind.DIRECT)
            Thread.sleep(3)
            receiver.stop()
            runCatching { DroplineTls.connectToEndpoints(listOf(endpoint), context).first.close() }.isSuccess
        }
        assertEquals(0, taken)
    }

    @Test
    fun strangerAtAPairedAddressReceivesNothing() = runBlocking {
        pair()
        val stored = sender.trustedPeersSnapshot().single()
        val port = receiver.listeningPort
        receiver.stop()
        val stranger = engine("stranger", port) { FileOutputStream(it) }
        stranger.start()
        try {
            val file = OutgoingFile("secret.txt") { ByteArrayInputStream("secret".toByteArray()) }
            val error = runCatching { sender.sendFiles(stored.fingerprint, listOf(file)) }.exceptionOrNull()

            assertEquals("Peer fingerprint mismatch", error?.message)
            assertEquals(emptyList<String>(), downloads.list()!!.toList())
        } finally {
            stranger.stop()
        }
    }

    @Test
    fun damagedSettingsAndPeersAreBackedUpBeforeBeingReplaced() {
        val dir = File(root, "damaged").apply { mkdirs() }
        for (name in listOf("peers.json", "config.json")) File(dir, name).writeText("{ damaged")
        val storage = PeerStorage(dir)

        storage.savePeers(storage.loadPeers())
        storage.saveConfig(storage.loadConfig("Phone"))

        val backups = dir.listFiles()!!.filter { ".corrupt." in it.name }
        assertEquals(2, backups.size)
        assertTrue(backups.all { it.readText() == "{ damaged" })
    }

    @Test
    fun fileThatGrowsWhileSendingStaysWithinItsAnnouncedSize() {
        val wire = ByteArrayOutputStream()
        val before = "line 1\n".toByteArray()

        DroplineProtocol.sendStream(wire, ByteArrayInputStream(before + "line 2\n".toByteArray()), before.size.toLong()) {}

        assertArrayEquals(before, wire.toByteArray())
    }

    private suspend fun <T> withFakeReceiver(answer: (SSLSocket) -> Unit, use: suspend () -> T): T {
        val port = receiver.listeningPort
        receiver.stop()
        val tls = DroplineTls.createSslContext(receiver.identity)
        val server = whenPortIsFree { DroplineTls.createServerSocket(tls, "127.0.0.1", port) }
        val worker = thread {
            runCatching {
                while (true) {
                    val socket = server.accept() as SSLSocket
                    val offer = runCatching { DroplineProtocol.readEnvelope(socket.inputStream) }.getOrNull() ?: continue
                    DroplineProtocol.writeEnvelope(
                        socket.outputStream,
                        DroplineProtocol.fileAccept(offer.getString("transfer_id"), true),
                    )
                    answer(socket)
                }
            }
        }
        try {
            return use()
        } finally {
            server.close()
            worker.join()
        }
    }

    private fun endlessInput() = object : InputStream() {
        private var left = 64 * 1024 * 1024
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int = minOf(len, left).also { left -= it }
    }

    private fun senderWithAndroidTls(stallTimeoutMs: Long = 30_000L): DroplineEngine {
        val provider = Conscrypt.newProvider()
        Security.insertProviderAt(provider, 1)
        try {
            return engine("sender", stallTimeoutMs = stallTimeoutMs) { throw UnsupportedOperationException() }
        } finally {
            Security.removeProvider(provider.name)
        }
    }

    @Test
    fun receiverThatStopsReadingFailsTheSend() = runBlocking {
        pair()
        val impatient = senderWithAndroidTls(stallTimeoutMs = 1_000L)
        val computer = receiver.identity.fingerprint
        val open = mutableListOf<SSLSocket>()
        withFakeReceiver({ open += it }) {
            val file = OutgoingFile("movie.mkv", openInput = ::endlessInput)
            val send = withTimeout(20_000L) { runCatching { impatient.sendFiles(computer, listOf(file)) } }
            assertEquals("Peer stopped receiving", send.exceptionOrNull()?.message)
        }
        open.forEach { it.close() }
    }

    @Test
    fun stopWorksWhileTheReceiverIsStuck() = runBlocking {
        pair()
        val stuck = CompletableDeferred<SSLSocket>()
        withFakeReceiver({ stuck.complete(it) }) {
            val backup = PhotoBackup(senderWithAndroidTls(), File(root, "sender"))
            val item = BackupItem("movie.mkv", "movie.mkv", ::endlessInput)
            val job = launch(Dispatchers.IO) { backup.run(receiver.identity.fingerprint, { listOf(item) }) { null } }
            withTimeout(20_000L) { stuck.await() }
            delay(1_000L)

            withTimeout(3_000L) { job.cancelAndJoin() }
            assertEquals("Stopped. 0 of 1 backed up.", backup.state.value?.message)
        }
        stuck.await().close()
    }

    private suspend fun CoroutineScope.assertStops(running: suspend () -> Unit, send: suspend (Job) -> Any) {
        val stop = Job()
        val result = async(Dispatchers.IO) { runCatching { send(stop) } }
        withTimeout(20_000L) { running() }
        stop.complete()
        val error = withTimeout(5_000L) { result.await() }.exceptionOrNull()
        assertTrue("$error", error is StoppedException)
    }

    @Test
    fun aSendCanBeStoppedWhileTheReceiverIsStuck() = runBlocking {
        pair()
        val computer = receiver.identity.fingerprint
        val phone = senderWithAndroidTls()
        for (file in listOf(OutgoingFile("movie.mkv", openInput = ::endlessInput), OutgoingFile("a.txt") { "x".byteInputStream() })) {
            val stuck = CompletableDeferred<SSLSocket>()
            withFakeReceiver({ stuck.complete(it) }) {
                assertStops({ stuck.await(); delay(500L) }) { phone.sendFiles(computer, listOf(file), stop = it) }
                assertEquals(null, phone.transfer.value)
            }
            stuck.await().close()
        }
    }

    @Test
    fun aSendCanBeStoppedBeforeTheReceiverAccepts() = runBlocking {
        pair()
        receiver.updateConfig(receiver.config.value.copy(autoAcceptPaired = false))
        val computer = receiver.identity.fingerprint
        val file = { name: String -> listOf(OutgoingFile(name) { name.byteInputStream() }) }

        assertStops({ receiver.pending.first { it.isNotEmpty() } }) { sender.sendFiles(computer, file("stopped.txt"), stop = it) }
        assertEquals(null, sender.transfer.value)
        receiver.respondRequest(receiver.pending.value.single().id, true)

        val approval = launch { receiver.respondRequest(receiver.pending.first { it.isNotEmpty() }.first().id, true) }
        sender.sendFiles(computer, file("next.txt"))
        approval.join()
        assertEquals(listOf("next.txt"), downloads.list()!!.toList())
    }

    @Test
    fun saveToCustomFolderPassesTreeUriAndReceivesFile() = runBlocking {
        val computer = TestDevice("computer")
        val phone = TestDevice("phone")
        try {
            phone.engine.start()
            computer.engine.start()
            val approvals = listOf(computer, phone).map { device ->
                launch { device.engine.respondRequest(device.nextRequest().id, true) }
            }
            computer.engine.pairTarget("127.0.0.1:${phone.engine.listeningPort}")
            approvals.forEach { it.join() }
            phone.engine.updateConfig(phone.engine.config.value.copy(autoAcceptPaired = false))

            val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FCustom"
            val bytes = "saved where I picked".toByteArray()
            val sending = async {
                computer.engine.sendFiles(phone.fingerprint, listOf(OutgoingFile("notes.txt") { bytes.inputStream() }))
            }
            val offer = phone.engine.pending
                .first { requests -> requests.any { it.kind is PendingKind.FileOffer } }
                .first { it.kind is PendingKind.FileOffer }
            phone.engine.respondRequestTo(offer.id, treeUri)

            val saved = File(phone.downloads, "notes.txt")
            assertEquals(listOf(saved.absolutePath), sending.await())
            assertArrayEquals(bytes, saved.readBytes())
            assertTrue("saw ${phone.receivedTreeUris}", phone.receivedTreeUris.contains(treeUri))
        } finally {
            computer.stop()
            phone.stop()
        }
    }

    @Test
    fun aSendCanBeStoppedWhileConnecting() = runBlocking {
        pair()
        val computer = receiver.identity.fingerprint
        val port = receiver.listeningPort
        receiver.stop()
        val phone = senderWithAndroidTls()
        val file = OutgoingFile("a.txt") { "x".byteInputStream() }
        whenPortIsFree { ServerSocket(port, 50, InetAddress.getByName("127.0.0.1")) }.use { silent ->
            val accepted = mutableListOf<Socket>()
            val connected: suspend () -> Unit = { withContext(Dispatchers.IO) { accepted += silent.accept() } }
            assertStops(connected) { phone.sendFiles(computer, listOf(file), stop = it) }
            assertStops(connected) { phone.sendNote(computer, "hi", it) }
            assertStops(connected) { phone.sendUrl(computer, "https://example.com", it) }
            accepted.forEach { it.close() }
        }
    }

    @Test
    fun aSendCanBeStoppedWhileTheFileIsPrepared() = runBlocking {
        pair()
        val reading = CompletableDeferred<Unit>()
        val slow = OutgoingFile("slow.bin") {
            object : InputStream() {
                private var left = 1_000
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    reading.complete(Unit)
                    Thread.sleep(10L)
                    return if (left-- > 0) len else -1
                }
            }
        }

        assertStops({ reading.await() }) { sender.sendFiles(receiver.identity.fingerprint, listOf(slow), stop = it) }
    }

    @Test
    fun aStopAfterEverythingArrivedStillCountsAsSent() = runBlocking {
        pair()
        val stop = Job()
        val confirmAfterStop = { socket: SSLSocket ->
            DroplineProtocol.readExact(socket.inputStream, 1)
            Thread.sleep(300L)
            stop.complete()
            Thread.sleep(300L)
            DroplineProtocol.writeEnvelope(socket.outputStream, DroplineProtocol.fileComplete("", true, listOf("saved")))
        }
        withFakeReceiver(confirmAfterStop) {
            val file = OutgoingFile("a.txt") { "x".byteInputStream() }
            assertEquals(listOf("saved"), sender.sendFiles(receiver.identity.fingerprint, listOf(file), stop = stop))
        }
        assertEquals(true to null, sender.transfer.value?.let { it.finished to it.error })
        assertEquals(1, sender.activity.value.count { it.kind == ActivityKind.FILE_SENT })
    }

    @Test
    fun slowSourceAndSlowConfirmationAreNotAStuckReceiver() = runBlocking {
        pair()
        val impatient = engine("sender", stallTimeoutMs = 1_000L) { throw UnsupportedOperationException() }
        val body = "slow".toByteArray()
        val slowlyConfirm = { socket: SSLSocket ->
            DroplineProtocol.readExact(socket.inputStream, body.size)
            Thread.sleep(2_500L)
            DroplineProtocol.writeEnvelope(socket.outputStream, DroplineProtocol.fileComplete("", true, listOf("saved")))
        }
        withFakeReceiver(slowlyConfirm) {
            val file = OutgoingFile("slow.txt") {
                object : ByteArrayInputStream(body) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        Thread.sleep(1_500L)
                        return super.read(b, off, len)
                    }
                }
            }
            assertEquals(listOf("saved"), impatient.sendFiles(receiver.identity.fingerprint, listOf(file)))
        }
    }

    @Test
    fun backupWaitsLongerForTheConfirmation() = runBlocking {
        pair()
        val impatient = engine("sender", confirmTimeoutMs = 500L) { throw UnsupportedOperationException() }
        val computer = receiver.identity.fingerprint
        val file = listOf(OutgoingFile("movie.mkv") { "x".byteInputStream() })
        val confirmLate = { socket: SSLSocket ->
            DroplineProtocol.readExact(socket.inputStream, 1)
            Thread.sleep(1_500L)
            runCatching {
                DroplineProtocol.writeEnvelope(socket.outputStream, DroplineProtocol.fileComplete("", true, listOf("saved")))
            }
            Unit
        }
        withFakeReceiver(confirmLate) {
            val send = runCatching { impatient.sendFiles(computer, file) }
            assertEquals("Timed out waiting for transfer confirmation", send.exceptionOrNull()?.message)
            assertEquals(listOf("saved"), impatient.sendFiles(computer, file, backup = true))
        }
    }

    @Test
    fun notesLinksAndClipboardOnlyGoToPairedDevices() = runBlocking {
        receiver.start()
        val nearby = receiver.identity.fingerprint
        val endpoint = PeerEndpoint("127.0.0.1", receiver.listeningPort, LinkKind.LAN)
        sender.recordDiscoveredPeer("id", "Nearby", OsKind.LINUX, nearby, endpoint)

        val results = listOf(
            runCatching { sender.sendNote(nearby, "hi") },
            runCatching { sender.sendUrl(nearby, "https://example.com") },
            runCatching { sender.sendClipboardText(nearby, "hi") },
        )

        assertEquals(List(3) { "Pair with this device first" }, results.map { it.exceptionOrNull()?.message })
    }

    @Test
    fun everyReceivedFileOfATransferIsOfferedToOpen() = runBlocking {
        pair()
        val computer = receiver.identity.fingerprint
        for ((names, count) in listOf(listOf("one.txt") to 1, listOf("two.txt", "three.txt") to 2)) {
            val sent = names.map { name -> OutgoingFile(name) { name.byteInputStream() } }
            val saved = sender.sendFiles(computer, sent)

            val item = withTimeout(10_000L) {
                receiver.activity.first { list ->
                    list.firstOrNull { it.kind == ActivityKind.FILE_RECEIVED }?.locations?.size == count
                }.first { it.kind == ActivityKind.FILE_RECEIVED }
            }

            assertEquals(names.map { File(downloads, it).absolutePath }, item.locations)
            assertEquals(saved, item.locations)
            assertTrue(item.locations.all { File(it).isFile })
            assertEquals(item.locations, receiver.transfer.value?.saved)
        }
    }

    @Test
    fun aFileOfKnownSizeIsReadOnlyOnce() = runBlocking {
        pair()
        val payload = ByteArray(512 * 1024) { (it % 251).toByte() }
        var openCount = 0
        val video = OutgoingFile("video.bin", size = payload.size.toLong()) {
            openCount++
            ByteArrayInputStream(payload)
        }

        val saved = sender.sendFiles(receiver.identity.fingerprint, listOf(video))

        assertEquals(1, openCount)
        assertEquals(listOf(File(downloads, "video.bin").absolutePath), saved)
        assertArrayEquals(payload, File(saved.single()).readBytes())
    }

    @Test
    fun aTamperedDigestIsRejectedAndKeepsNothing() = runBlocking {
        pair()
        val bytes = "hello".toByteArray()
        val meta = FileMeta("video.bin", bytes.size.toLong(), "")
        val endpoint = listOf(PeerEndpoint("127.0.0.1", receiver.listeningPort, LinkKind.DIRECT))
        val socket = DroplineTls.connectToEndpoints(endpoint, DroplineTls.createSslContext(sender.identity)).first
        socket.use {
            val offer = DroplineProtocol.fileOffer("tampered", listOf(meta), meta.size, streamedHashes = true)
            DroplineProtocol.writeEnvelope(it.outputStream, offer)
            val accept = DroplineProtocol.readEnvelope(it.inputStream)
            assertTrue(accept.getBoolean("accepted"))
            assertTrue(accept.getBoolean("streamed_hashes"))
            it.outputStream.write(bytes)
            it.outputStream.flush()
            val lie = listOf(sha256Hex("bye".toByteArray()))
            DroplineProtocol.writeEnvelope(it.outputStream, DroplineProtocol.fileDigests("tampered", lie))

            val complete = DroplineProtocol.readEnvelope(it.inputStream)

            assertFalse(complete.getBoolean("ok"))
            assertEquals("SHA-256 mismatch for video.bin", DroplineProtocol.optNonEmpty(complete, "reason"))
        }
        assertEquals(emptyList<String>(), downloads.list()!!.toList())
    }

    @Test
    fun fileOffersCarryTheBackupBatch() {
        val files = listOf(FileMeta("a.jpg", 1L, ""))
        val batched = DroplineProtocol.fileOffer("id", files, 1L, backup = true, batch = Batch(12, 100))

        assertEquals(12, batched.getJSONObject("batch").getInt("number"))
        assertEquals(100, batched.getJSONObject("batch").getInt("total"))
        assertFalse(DroplineProtocol.fileOffer("id", files, 1L).has("batch"))
    }

    @Test
    fun photosAreGroupedByTheirFolder() {
        val folders = mapOf(
            "/storage/emulated/0/DCIM/Camera/a.jpg" to CAMERA_FOLDER,
            "/storage/emulated/0/DCIM/Camera/burst/a.jpg" to CAMERA_FOLDER,
            "/storage/1A2B-3C4D/DCIM/camera/a.jpg" to CAMERA_FOLDER,
            "/storage/emulated/0/OldPhone/DCIM/Camera/a.jpg" to CAMERA_FOLDER,
            "/storage/emulated/0/DCIM/CameraX/a.jpg" to "DCIM/CameraX",
            "/storage/emulated/0/Pictures/Instagram/a.jpg" to "Pictures/Instagram",
            "/storage/emulated/0/a.jpg" to "",
        )

        assertEquals(folders, folders.mapValues { photoFolder(it.key) })
    }

    @Test
    fun chosenPhotoFoldersAreRemembered() {
        val storage = PeerStorage(File(root, "folders").apply { mkdirs() })
        val chosen = setOf("Pictures/Instagram", "")
        storage.saveConfig(AppConfig(photoFolders = chosen))
        assertEquals(chosen, storage.loadConfig("Phone").photoFolders)

        File(root, "folders/config.json").writeText("""{"device_name":"Phone"}""")
        assertEquals(setOf(CAMERA_FOLDER), storage.loadConfig("Phone").photoFolders)
    }
}
