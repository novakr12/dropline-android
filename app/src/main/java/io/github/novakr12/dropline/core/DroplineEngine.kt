package io.github.novakr12.dropline.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

data class OutgoingFile(
    val name: String,
    val openInput: () -> InputStream,
)

interface ReceivedFileHandle {
    val output: OutputStream
    val location: String
    fun commit()
    fun abort()
}

interface DroplineCallbacks {
    fun createReceivedFile(receiveId: Long, index: Int, relPath: String): ReceivedFileHandle
    fun onClipboardText(peerName: String, text: String)
    fun onOpenUrl(peerName: String, url: String)
    fun onNote(peerName: String, text: String)
    fun onFileReceived(peerName: String, summary: String, locations: List<String>)
    fun onPaired(peerName: String)
}

class DroplineEngine(
    storageDir: File,
    defaultDeviceName: String,
    private val callbacks: DroplineCallbacks,
    private val bindHost: String = "0.0.0.0",
    private val portOverride: Int? = null,
    private val networkIpProvider: () -> NetworkIps = ::detectNetworkIps,
    private val stallTimeoutMs: Long = 30_000L,
    private val confirmTimeoutMs: Long = 65_000L,
) {
    val storage = PeerStorage(storageDir)
    val identity: DeviceIdentity = DeviceIdentity.loadOrCreate(storageDir)
    private val sslContext: SSLContext = DroplineTls.createSslContext(identity)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connSemaphore = Semaphore(MAX_INBOUND_CONNECTIONS)

    @Volatile
    private var serverSocket: SSLServerSocket? = null
    private var acceptJob: Job? = null

    private val lock = Any()
    private val nextId = AtomicLong(1)
    private val trustedByFp = linkedMapOf<String, TrustedPeer>()
    private val liveByFp = linkedMapOf<String, DiscoveredPeer>()
    private val pendingDeferreds = ConcurrentHashMap<Long, CompletableDeferred<Boolean>>()

    private val _config = MutableStateFlow(storage.loadConfig(defaultDeviceName))
    val config: StateFlow<AppConfig> = _config.asStateFlow()

    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers.asStateFlow()

    private val _pending = MutableStateFlow<List<PendingRequest>>(emptyList())
    val pending: StateFlow<List<PendingRequest>> = _pending.asStateFlow()

    private val _pairProgress = MutableStateFlow<PairProgress?>(null)
    val pairProgress: StateFlow<PairProgress?> = _pairProgress.asStateFlow()

    private val _transfer = MutableStateFlow<TransferProgress?>(null)
    val transfer: StateFlow<TransferProgress?> = _transfer.asStateFlow()

    private val _activity = MutableStateFlow<List<ActivityItem>>(emptyList())
    val activity: StateFlow<List<ActivityItem>> = _activity.asStateFlow()

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    @Volatile
    var listeningPort: Int = portOverride ?: _config.value.port
        private set

    init {
        for (tp in storage.loadPeers()) {
            trustedByFp[tp.fingerprint.lowercase(Locale.ROOT)] = tp
        }
        publishMergedPeers()
    }

    @Synchronized
    fun start() {
        if (serverSocket != null) return
        val bindPort = portOverride ?: _config.value.port
        val server = try {
            DroplineTls.createServerSocket(sslContext, bindHost, bindPort)
        } catch (e: Exception) {
            if (portOverride == null && bindPort != 0) {
                _notices.tryEmit("Port $bindPort busy; using fallback port")
                DroplineTls.createServerSocket(sslContext, bindHost, 0)
            } else {
                throw e
            }
        }
        serverSocket = server
        listeningPort = server.localPort
        acceptJob = scope.launch {
            while (!server.isClosed) {
                try {
                    val client = server.accept() as SSLSocket
                    if (!isActive || !connSemaphore.tryAcquire()) {
                        try {
                            client.close()
                        } catch (_: Exception) {
                        }
                        continue
                    }
                    scope.launch {
                        try {
                            handleConnection(client)
                        } finally {
                            connSemaphore.release()
                        }
                    }
                } catch (_: Exception) {
                    if (server.isClosed) break
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        for ((_, d) in pendingDeferreds) {
            d.complete(false)
        }
        pendingDeferreds.clear()
        _pending.value = emptyList()
    }

    fun clearTransfer() {
        _transfer.value = null
    }

    /** Updates config and returns true if the device name changed (caller should restart NSD). */
    fun updateConfig(cfg: AppConfig, quiet: Boolean = false): Boolean {
        val prev = _config.value
        val nameChanged = prev.deviceName != cfg.deviceName
        val portChanged = prev.port != cfg.port && portOverride == null
        _config.value = cfg
        storage.saveConfig(cfg)
        if (!quiet) {
            _notices.tryEmit(
                if (portChanged) "Settings saved (restart to apply port change)" else "Settings saved"
            )
        }
        return nameChanged
    }

    fun pairingUri(): String {
        val ips = advertisedIps()
        return PairingInfo(
            name = _config.value.deviceName,
            fingerprint = identity.fingerprint,
            port = listeningPort,
            lanIp = ips.lanIp,
            tailscaleIp = ips.tailscaleIp,
            magicDns = null,
        ).toUri()
    }

    private fun advertisedIps(): NetworkIps {
        if (bindHost == "127.0.0.1" || bindHost == "localhost") {
            return NetworkIps(lanIp = bindHost, tailscaleIp = null)
        }
        return networkIpProvider()
    }

    fun respondRequest(id: Long, accept: Boolean) {
        pendingDeferreds.remove(id)?.complete(accept)
        _pending.update { list -> list.filterNot { it.id == id } }
    }

    fun recordDiscoveredPeer(
        deviceId: String,
        name: String,
        os: OsKind,
        fingerprint: String,
        endpoint: PeerEndpoint,
    ) {
        val key = fingerprint.lowercase(Locale.ROOT)
        if (key.isEmpty() || key == identity.fingerprint.lowercase(Locale.ROOT)) return
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val existing = liveByFp[key]
            if (existing != null) {
                val eps = existing.endpoints.toMutableList()
                if (eps.none { it.host == endpoint.host && it.port == endpoint.port }) {
                    eps.add(endpoint)
                }
                liveByFp[key] = existing.copy(
                    name = name,
                    os = os,
                    endpoints = eps,
                    paired = trustedByFp.containsKey(key),
                    online = true,
                    lastSeenMs = now,
                )
            } else {
                liveByFp[key] = DiscoveredPeer(
                    deviceId = deviceId,
                    name = name,
                    os = os,
                    fingerprint = key,
                    endpoints = listOf(endpoint),
                    paired = trustedByFp.containsKey(key),
                    online = true,
                    lastSeenMs = now,
                )
            }
        }
        publishMergedPeers()
    }

    fun markPeerOffline(fingerprint: String) {
        val key = fingerprint.lowercase(Locale.ROOT)
        val changed = synchronized(lock) {
            val existing = liveByFp[key] ?: return@synchronized false
            if (!existing.online) return@synchronized false
            liveByFp[key] = existing.copy(online = false)
            true
        }
        if (changed) publishMergedPeers()
    }

    private fun markPeerOfflineIfStale(fingerprint: String, maxAgeMs: Long) {
        val key = fingerprint.lowercase(Locale.ROOT)
        val now = System.currentTimeMillis()
        val changed = synchronized(lock) {
            val existing = liveByFp[key] ?: return@synchronized false
            if (!existing.online || now - existing.lastSeenMs < maxAgeMs) {
                return@synchronized false
            }
            liveByFp[key] = existing.copy(online = false)
            true
        }
        if (changed) publishMergedPeers()
    }

    fun trustedPeersSnapshot(): List<TrustedPeer> = synchronized(lock) {
        trustedByFp.values.toList()
    }

    fun unpair(fingerprint: String) {
        val key = fingerprint.lowercase(Locale.ROOT)
        synchronized(lock) {
            trustedByFp.remove(key)
            storage.savePeers(trustedByFp.values.toList())
            val live = liveByFp[key]
            if (live != null) liveByFp[key] = live.copy(paired = false)
        }
        publishMergedPeers()
        _notices.tryEmit("Device unpaired")
    }

    suspend fun probeTrustedPeers() = withContext(Dispatchers.IO) {
        val snapshot = _peers.value.filter { it.paired }
        if (snapshot.isEmpty()) return@withContext
        coroutineScope {
            snapshot.map { tp ->
                async {
                    var reached = false
                    for (ep in tp.endpoints) {
                        try {
                            val (sock, link, fp) = DroplineTls.connectToEndpoints(listOf(ep), sslContext)
                            sock.use {
                                val ips = advertisedIps()
                                val hello = DroplineProtocol.hello(
                                    deviceId = identity.deviceId,
                                    name = _config.value.deviceName,
                                    os = OsKind.ANDROID,
                                    port = listeningPort,
                                    lanIp = ips.lanIp,
                                    tailscaleIp = ips.tailscaleIp,
                                    magicDns = null,
                                )
                                DroplineProtocol.writeEnvelope(it.outputStream, hello)
                                val reply = DroplineProtocol.readEnvelope(it.inputStream)
                                if (reply.optString("type") == "hello" && fp.equals(tp.fingerprint, ignoreCase = true)) {
                                    recordDiscoveredPeer(
                                        deviceId = reply.optString("device_id", tp.deviceId),
                                        name = reply.optString("name", tp.name),
                                        os = OsKind.parse(reply.optString("os")),
                                        fingerprint = fp,
                                        endpoint = PeerEndpoint(ep.host, reply.optInt("port", ep.port), link),
                                    )
                                    reached = true
                                }
                            }
                            if (reached) break
                        } catch (_: Exception) {
                        }
                    }
                    if (!reached) {
                        markPeerOfflineIfStale(tp.fingerprint, PEER_STALE_MS)
                    }
                }
            }.awaitAll()
        }
    }

    private fun connectVerified(peerFp: String, guard: SocketGuard): Triple<String, SSLSocket, LinkKind> {
        val (peerName, endpoints) = resolveEndpoints(peerFp)
        val (sock, link, _) = DroplineTls.connectToEndpoints(endpoints, sslContext, peerFp, guard::track)
        return Triple(peerName, sock, link)
    }

    private suspend fun sendToPaired(
        peerFp: String,
        opName: String,
        stop: Job = Job(),
        write: (OutputStream) -> Unit,
    ): Pair<String, LinkKind> {
        val paired = synchronized(lock) { trustedByFp.containsKey(peerFp.lowercase(Locale.ROOT)) }
        check(paired) { "Pair with this device first" }
        val guard = SocketGuard(stallTimeoutMs, stop)
        return guard.run {
            val (peerName, sock, link) = connectVerified(peerFp, guard)
            sock.use {
                write(guard.outputOf(it))
                guard.allSent = true
                expectAck(it, opName)
            }
            peerName to link
        }
    }

    private fun expectAck(sock: SSLSocket, opName: String) {
        val ack = DroplineProtocol.readEnvelope(sock.inputStream)
        if (ack.optString("type") != "ack" || !ack.optBoolean("ok", false)) {
            throw IllegalStateException(DroplineProtocol.optNonEmpty(ack, "reason") ?: "$opName rejected")
        }
    }

    suspend fun pairTarget(target: String, displayName: String? = null): Pair<TrustedPeer, String> =
        withContext(Dispatchers.IO) {
            try {
                val trimmed = target.trim()
                val (endpoints, expectedFp, uriName) = if (trimmed.startsWith("dropline://pair?")) {
                    val info = PairingInfo.fromUri(trimmed)
                    Triple(info.endpoints(), info.fingerprint, info.name.takeIf { it.isNotBlank() })
                } else {
                    val (host, port) = parseHostPort(trimmed)
                        ?: throw IllegalArgumentException("Invalid host:port")
                    Triple(listOf(PeerEndpoint(host, port, LinkKind.DIRECT)), null, null)
                }

                val label = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: uriName ?: trimmed
                _pairProgress.value = PairProgress(
                    target = label,
                    peerFp = expectedFp,
                    stage = PairStage.CONNECTING,
                    sasCode = null,
                )

                val (sock, link, peerFp) = DroplineTls.connectToEndpoints(endpoints, sslContext, expectedFp)
                sock.use {
                    val alreadyTrusted = synchronized(lock) {
                        trustedByFp.containsKey(peerFp.lowercase(Locale.ROOT))
                    }
                    val nonce = DeviceIdentity.randomNonce()
                    val ips = advertisedIps()
                    val req = DroplineProtocol.pairRequest(
                        name = _config.value.deviceName,
                        os = OsKind.ANDROID,
                        port = listeningPort,
                        lanIp = ips.lanIp,
                        tailscaleIp = ips.tailscaleIp,
                        magicDns = null,
                        commitment = DeviceIdentity.pairCommitment(identity.fingerprint, peerFp, nonce),
                    )
                    DroplineProtocol.writeEnvelope(it.outputStream, req)
                    it.soTimeout = 10_000
                    val peerNonce = try {
                        DroplineProtocol.readEnvelope(it.inputStream)
                            .takeIf { m -> m.optString("type") == "pair_nonce" }
                            ?.let { m -> DroplineProtocol.optNonEmpty(m, "nonce") }
                    } catch (_: SocketTimeoutException) {
                        null
                    } ?: throw IllegalStateException("No pairing reply; update Dropline on the other device")
                    val code = DeviceIdentity.sasCode(identity.fingerprint, peerFp, nonce, peerNonce)
                    DroplineProtocol.writeEnvelope(it.outputStream, DroplineProtocol.pairNonce(nonce))
                    _pairProgress.value = PairProgress(
                        target = label,
                        peerFp = peerFp,
                        stage = PairStage.WAITING_FOR_APPROVAL,
                        sasCode = code,
                    )
                    it.soTimeout = 65_000
                    val resp = DroplineProtocol.readEnvelope(it.inputStream)
                    if (resp.optString("type") != "pair_response") {
                        throw IllegalStateException("Unexpected response to pair request")
                    }
                    if (!resp.optBoolean("accepted", false)) {
                        throw IllegalStateException(DroplineProtocol.optNonEmpty(resp, "reason") ?: "Pairing declined")
                    }

                    val peerName = resp.optString("name", "Dropline Device")
                    if (expectedFp == null && !alreadyTrusted) {
                        _pairProgress.value = null
                        val confirmed = awaitApproval(
                            PendingRequest(
                                id = nextId.getAndIncrement(),
                                peerName = peerName,
                                peerOs = OsKind.parse(resp.optString("os")),
                                peerFp = peerFp,
                                sasCode = code,
                                kind = PendingKind.ConfirmPair,
                            )
                        )
                        if (!confirmed) throw IllegalStateException("Pairing cancelled: code not confirmed")
                    }
                    val trusted = TrustedPeer(
                        deviceId = peerFp.take(16),
                        name = peerName,
                        os = OsKind.parse(resp.optString("os")),
                        fingerprint = peerFp,
                        lanIp = DroplineProtocol.optNonEmpty(resp, "lan_ip")
                            ?: endpoints.firstOrNull { e -> e.kind == LinkKind.LAN || e.kind == LinkKind.DIRECT }?.host,
                        tailscaleIp = DroplineProtocol.optNonEmpty(resp, "tailscale_ip")
                            ?: endpoints.firstOrNull { e -> e.kind == LinkKind.TAILSCALE }?.host,
                        magicDns = DroplineProtocol.optNonEmpty(resp, "magic_dns"),
                        port = resp.optInt("port", DroplineConstants.DEFAULT_PORT),
                        pairedAtMs = System.currentTimeMillis(),
                    ).rememberAddress(it.inetAddress?.hostAddress)
                    saveTrustedPeer(trusted)
                    emitActivity(peerName, ActivityKind.PAIRED, "Paired via ${link.label}", "SAS $code")
                    callbacks.onPaired(peerName)
                    trusted to code
                }
            } finally {
                _pairProgress.value = null
            }
        }

    suspend fun sendFiles(
        peerFp: String,
        files: List<OutgoingFile>,
        backup: Boolean = false,
        batch: Batch? = null,
        stop: Job = Job(),
        report: (TransferProgress) -> Unit = { _transfer.value = it },
    ): List<String> = withContext(Dispatchers.IO) {
        require(files.isNotEmpty()) { "No files selected" }
        val (peerName, _) = resolveEndpoints(peerFp)
        val transferId = "${java.lang.Long.toHexString(System.currentTimeMillis())}-${nextId.getAndIncrement()}"
        val guard = SocketGuard(stallTimeoutMs, stop)
        try {
            guard.run { sendFilesInner(peerFp, files, transferId, peerName, backup, batch, guard, report) }
        } catch (e: StoppedException) {
            _transfer.update { shown -> shown?.takeIf { it.transferId != transferId } }
            throw e
        } catch (e: Throwable) {
            if (!backup) {
                report(
                    TransferProgress(
                        transferId, peerName, TransferDirection.SEND, "", 0, files.size,
                        0L, 0L, finished = true, error = e.message ?: "Send failed",
                    )
                )
            }
            throw e
        }
    }

    private suspend fun sendFilesInner(
        peerFp: String,
        files: List<OutgoingFile>,
        transferId: String,
        peerName: String,
        backup: Boolean,
        batch: Batch?,
        guard: SocketGuard,
        report: (TransferProgress) -> Unit,
    ): List<String> {
        report(
            TransferProgress(
                transferId = transferId,
                peerName = peerName,
                direction = TransferDirection.SEND,
                currentFile = "Preparing…",
                filesDone = 0,
                filesTotal = files.size,
                bytesDone = 0L,
                bytesTotal = 0L,
                finished = false,
            )
        )

        if (!backup) connectVerified(peerFp, guard).second.close()

        val metas = mutableListOf<FileMeta>()
        var totalBytes = 0L
        for (f in files) {
            val safeName = sanitizeRelPath(f.name) ?: throw IllegalArgumentException("Invalid file name: ${f.name}")
            val (size, sha) = f.openInput().use { DroplineProtocol.hashStream(it, guard::checkOpen) }
            totalBytes += size
            metas.add(FileMeta(safeName, size, sha))
        }

        val (_, sock, link) = connectVerified(peerFp, guard)
        return sock.use {
            val out = guard.outputOf(it)
            it.soTimeout = 65_000 // The other side has 60 s to approve.
            val offer = DroplineProtocol.fileOffer(transferId, metas, totalBytes, backup, batch)
            val offerBytes = offer.toString().toByteArray(StandardCharsets.UTF_8).size
            check(offerBytes <= DroplineConstants.MAX_TRUSTED_ENVELOPE_BYTES) {
                "Too many files for one transfer; send fewer at a time"
            }
            val accept = try {
                DroplineProtocol.writeEnvelope(out, offer)
                DroplineProtocol.readEnvelope(it.inputStream)
            } catch (e: IOException) {
                if (offerBytes <= DroplineConstants.MAX_ENVELOPE_BYTES) throw e
                throw IOException("${e.message} (an older Dropline there can't take this many files; update it)", e)
            }
            if (accept.optString("type") != "file_accept" || !accept.optBoolean("accepted", false)) {
                throw IllegalStateException(DroplineProtocol.optNonEmpty(accept, "reason") ?: "Transfer declined")
            }

            val complete = coroutineScope {
                it.soTimeout = 0
                val reply = async {
                    runCatching {
                        DroplineProtocol.readEnvelope(it.inputStream, DroplineConstants.MAX_TRUSTED_ENVELOPE_BYTES)
                    }
                }
                try {
                    val sendError = runCatching {
                        sendFileContents(out, files, metas, transferId, peerName, report) { reply.isCompleted }
                        guard.allSent = true
                    }.exceptionOrNull()
                    val patience = when {
                        sendError != null -> FAILURE_REASON_TIMEOUT_MS
                        backup -> BACKUP_CONFIRM_TIMEOUT_MS
                        else -> confirmTimeoutMs
                    }
                    val answer = withTimeoutOrNull(patience) { reply.await() }
                    answer?.getOrNull()
                        ?: throw sendError
                            ?: answer?.exceptionOrNull()
                            ?: SocketTimeoutException("Timed out waiting for transfer confirmation")
                } finally {
                    it.close()
                }
            }
            if (complete.optString("type") != "file_complete" || !complete.optBoolean("ok", false)) {
                throw IllegalStateException(DroplineProtocol.optNonEmpty(complete, "reason") ?: "Transfer failed on peer")
            }

            val savedArr = complete.optJSONArray("saved_paths")
            val saved = buildList {
                if (savedArr != null) {
                    for (i in 0 until savedArr.length()) add(savedArr.optString(i))
                }
            }
            if (backup) return@use saved
            report(
                TransferProgress(
                    transferId, peerName, TransferDirection.SEND, "", files.size, files.size,
                    totalBytes, totalBytes, finished = true,
                )
            )
            val summary = if (files.size == 1) metas[0].relPath else "${files.size} files"
            emitActivity(peerName, ActivityKind.FILE_SENT, summary, "${formatBytes(totalBytes)} via ${link.label}")
            saved
        }
    }

    private fun sendFileContents(
        out: OutputStream,
        files: List<OutgoingFile>,
        metas: List<FileMeta>,
        transferId: String,
        peerName: String,
        report: (TransferProgress) -> Unit,
        stopped: () -> Boolean,
    ) {
        val totalBytes = metas.sumOf { it.size }
        var bytesDone = 0L
        for ((idx, f) in files.withIndex()) {
            val meta = metas[idx]
            var localDone = 0L
            var lastEmit = 0L
            f.openInput().use { input ->
                DroplineProtocol.sendStream(out, input, meta.size) { chunk ->
                    check(!stopped()) { "Peer stopped receiving" }
                    localDone += chunk
                    val now = System.currentTimeMillis()
                    if (now - lastEmit >= 80 || bytesDone + localDone == totalBytes) {
                        report(
                            TransferProgress(
                                transferId = transferId,
                                peerName = peerName,
                                direction = TransferDirection.SEND,
                                currentFile = meta.relPath,
                                filesDone = idx,
                                filesTotal = files.size,
                                bytesDone = bytesDone + localDone,
                                bytesTotal = totalBytes,
                                finished = false,
                                fileBytesDone = localDone,
                                fileBytesTotal = meta.size,
                            )
                        )
                        lastEmit = now
                    }
                }
            }
            bytesDone += meta.size
        }
    }

    suspend fun sendClipboardText(peerFp: String, text: String): LinkKind = withContext(Dispatchers.IO) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        require(bytes.isNotEmpty()) { "Clipboard is empty" }
        require(bytes.size <= DroplineConstants.MAX_CLIPBOARD_BYTES) { "Clipboard exceeds 16 MB" }
        val (peerName, link) = sendToPaired(peerFp, "Clipboard push") {
            DroplineProtocol.writeEnvelope(
                it,
                DroplineProtocol.clipboardPush(
                    "text",
                    bytes.size.toLong(),
                    sha256Hex(bytes),
                ),
            )
            it.write(bytes)
            it.flush()
        }
        val preview = previewLine(text, 64)
        emitActivity(peerName, ActivityKind.CLIPBOARD_SENT, preview, "via ${link.label}")
        link
    }

    suspend fun sendUrl(peerFp: String, url: String, stop: Job = Job()): LinkKind = withContext(Dispatchers.IO) {
        val clean = validateOpenUrl(url) ?: throw IllegalArgumentException("Only http:// and https:// URLs are allowed")
        val (peerName, link) = sendToPaired(peerFp, "URL push", stop) {
            DroplineProtocol.writeEnvelope(it, DroplineProtocol.openUrl(clean))
        }
        emitActivity(peerName, ActivityKind.URL_SENT, clean, "via ${link.label}")
        link
    }

    suspend fun sendNote(peerFp: String, text: String, stop: Job = Job()): LinkKind = withContext(Dispatchers.IO) {
        val clean = text.trim()
        require(clean.isNotEmpty()) { "Note is empty" }
        val (peerName, link) = sendToPaired(peerFp, "Note push", stop) {
            DroplineProtocol.writeEnvelope(it, DroplineProtocol.notePush(clean))
        }
        emitActivity(peerName, ActivityKind.NOTE_SENT, clean, "via ${link.label}")
        link
    }

    private suspend fun handleConnection(socket: SSLSocket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 5_000
                sock.startHandshake()
                sock.soTimeout = 15_000
                Connection(sock).handle()
            } catch (_: Exception) {
            }
        }
    }

    private inner class Connection(private val sock: SSLSocket) {
        private val peerFp = DroplineTls.peerFingerprint(sock)
        private val remoteHost = (sock.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: ""
        private val trusted = synchronized(lock) { trustedByFp[peerFp.lowercase(Locale.ROOT)] }

        suspend fun handle() {
            val msg = DroplineProtocol.readEnvelope(
                sock.inputStream,
                if (trusted != null) {
                    DroplineConstants.MAX_TRUSTED_ENVELOPE_BYTES
                } else {
                    DroplineConstants.MAX_ENVELOPE_BYTES
                },
            )
            sock.soTimeout = 30_000

            when (msg.optString("type")) {
                "ping" -> send(JSONObject().put("type", "pong"))
                "hello" -> onHello(msg)
                "pair_request" -> onPairRequest(msg)
                "file_offer" -> onFileOffer(msg)
                "clipboard_push" -> onClipboardPush(msg)
                "open_url" -> onOpenUrl(msg)
                "note_push" -> onNotePush(msg)
            }
        }

        private fun send(message: JSONObject) = DroplineProtocol.writeEnvelope(sock.outputStream, message)

        private fun ack(ok: Boolean, reason: String? = null) = send(DroplineProtocol.ack(ok, reason))

        private fun trustedOrRefuse(): TrustedPeer? {
            if (trusted == null) ack(false, "untrusted peer")
            return trusted
        }

        private fun onHello(msg: JSONObject) {
            val ips = advertisedIps()
            val reply = DroplineProtocol.hello(
                deviceId = identity.deviceId,
                name = _config.value.deviceName,
                os = OsKind.ANDROID,
                port = listeningPort,
                lanIp = ips.lanIp,
                tailscaleIp = ips.tailscaleIp,
                magicDns = null,
            )
            send(reply)
            val tsIp = DroplineProtocol.optNonEmpty(msg, "tailscale_ip")
            val kind = if (tsIp == remoteHost) LinkKind.TAILSCALE else LinkKind.LAN
            recordDiscoveredPeer(
                deviceId = msg.optString("device_id", peerFp.take(16)),
                name = msg.optString("name", remoteHost),
                os = OsKind.parse(msg.optString("os")),
                fingerprint = peerFp,
                endpoint = PeerEndpoint(remoteHost, msg.optInt("port", DroplineConstants.DEFAULT_PORT), kind),
            )
            synchronized(lock) {
                val current = trustedByFp[peerFp.lowercase(Locale.ROOT)]
                val updated = current?.rememberAddress(remoteHost.takeIf { it != tsIp })
                if (updated != null && updated != current) saveTrustedPeer(updated)
            }
        }

        private suspend fun onPairRequest(msg: JSONObject) {
            val name = msg.optString("name", remoteHost.ifBlank { "Device" })
            val os = OsKind.parse(msg.optString("os"))
            val port = msg.optInt("port", DroplineConstants.DEFAULT_PORT)
            val lanIp = DroplineProtocol.optNonEmpty(msg, "lan_ip") ?: remoteHost.takeIf { it.isNotBlank() }
            val tsIp = DroplineProtocol.optNonEmpty(msg, "tailscale_ip")
            val dns = DroplineProtocol.optNonEmpty(msg, "magic_dns")

            val commitment = DroplineProtocol.optNonEmpty(msg, "commitment")
            if (commitment == null) {
                send(pairResponse(false, "update Dropline on this device to pair"))
                return
            }
            val nonce = DeviceIdentity.randomNonce()
            send(DroplineProtocol.pairNonce(nonce))
            val reveal = DroplineProtocol.readEnvelope(sock.inputStream)
            val peerNonce = reveal.optString("nonce")
            if (reveal.optString("type") != "pair_nonce" ||
                DeviceIdentity.pairCommitment(peerFp, identity.fingerprint, peerNonce) != commitment
            ) {
                return
            }
            val code = DeviceIdentity.sasCode(peerFp, identity.fingerprint, peerNonce, nonce)

            val accepted = trusted != null || awaitApproval(
                PendingRequest(
                    id = nextId.getAndIncrement(),
                    peerName = name,
                    peerOs = os,
                    peerFp = peerFp,
                    sasCode = code,
                    kind = PendingKind.Pair,
                )
            )
            if (accepted) {
                saveTrustedPeer(
                    TrustedPeer(
                        deviceId = peerFp.take(16),
                        name = name,
                        os = os,
                        fingerprint = peerFp,
                        lanIp = lanIp,
                        tailscaleIp = tsIp,
                        magicDns = dns,
                        port = port,
                        pairedAtMs = System.currentTimeMillis(),
                    ).rememberAddress(remoteHost)
                )
                emitActivity(name, ActivityKind.PAIRED, "Paired", "SAS $code")
                callbacks.onPaired(name)
            }
            send(pairResponse(accepted, if (accepted) null else "pairing declined"))
        }

        private suspend fun onFileOffer(msg: JSONObject) {
            val transferId = msg.optString("transfer_id")
            val files = DroplineProtocol.parseFileList(msg.getJSONArray("files"))
            val totalBytes = msg.optLong("total_bytes")
            val peerName = trusted?.name ?: remoteHost.ifBlank { "Device" }
            val accepted = (trusted != null && _config.value.autoAcceptPaired) || awaitApproval(
                PendingRequest(
                    id = nextId.getAndIncrement(),
                    peerName = peerName,
                    peerOs = trusted?.os ?: OsKind.UNKNOWN,
                    peerFp = peerFp,
                    sasCode = "",
                    kind = PendingKind.FileOffer(transferId, files, totalBytes),
                )
            )
            send(DroplineProtocol.fileAccept(transferId, accepted, if (accepted) null else "declined"))
            if (!accepted) return

            val progress = TransferProgress(
                transferId, peerName, TransferDirection.RECEIVE,
                "", 0, files.size, 0L, totalBytes, finished = false,
            )
            val saved = receiveFiles(files, progress) ?: return
            _transfer.value = progress.copy(
                filesDone = files.size,
                bytesDone = files.sumOf { it.size },
                finished = true,
                saved = saved,
            )
            send(DroplineProtocol.fileComplete(transferId, true, saved))
            val summary = if (files.size == 1) files[0].relPath else "${files.size} files"
            emitActivity(peerName, ActivityKind.FILE_RECEIVED, summary, formatBytes(totalBytes), saved)
            callbacks.onFileReceived(peerName, summary, saved)
        }

        private fun receiveFiles(files: List<FileMeta>, progress: TransferProgress): List<String>? {
            val receiveId = nextId.getAndIncrement()
            val saved = mutableListOf<String>()
            var bytesDone = 0L
            for ((idx, meta) in files.withIndex()) {
                var handle: ReceivedFileHandle? = null
                var received = bytesDone
                var lastEmit = 0L
                try {
                    val safeRel = requireNotNull(sanitizeRelPath(meta.relPath)) { "unsafe path" }
                    handle = callbacks.createReceivedFile(receiveId, idx, safeRel)
                    handle.output.use { out ->
                        DroplineProtocol.recvStream(sock.inputStream, meta, out) { chunk ->
                            received += chunk
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 80 || received == progress.bytesTotal) {
                                _transfer.value = progress.copy(
                                    currentFile = safeRel,
                                    filesDone = idx,
                                    bytesDone = received,
                                    fileBytesDone = received - bytesDone,
                                    fileBytesTotal = meta.size,
                                )
                                lastEmit = now
                            }
                        }
                    }
                    handle.commit()
                    saved.add(handle.location)
                    bytesDone += meta.size
                } catch (e: Exception) {
                    handle?.abort()
                    val reason = e.message ?: "receive error"
                    _transfer.value = progress.copy(
                        currentFile = meta.relPath,
                        filesDone = idx,
                        bytesDone = bytesDone,
                        finished = true,
                        error = reason,
                    )
                    send(DroplineProtocol.fileComplete(progress.transferId, false, emptyList(), reason))
                    discardIncoming()
                    return null
                }
            }
            return saved
        }

        private fun discardIncoming() {
            val deadline = System.nanoTime() + DISCARD_TIMEOUT_MS * 1_000_000L
            val buf = ByteArray(DroplineConstants.CHUNK_SIZE)
            sock.soTimeout = DISCARD_TIMEOUT_MS
            while (System.nanoTime() < deadline && sock.inputStream.read(buf) >= 0) Unit
        }

        private fun onClipboardPush(msg: JSONObject) {
            val peer = trustedOrRefuse() ?: return
            val size = msg.optLong("size", -1L)
            if (size < 0 || size > DroplineConstants.MAX_CLIPBOARD_BYTES) {
                ack(false, "invalid size")
                return
            }
            val data = DroplineProtocol.readExact(sock.inputStream, size.toInt())
            val gotSha = sha256Hex(data)
            if (!gotSha.equals(msg.optString("sha256"), ignoreCase = true)) {
                ack(false, "SHA-256 mismatch")
                return
            }
            val kind = msg.optString("kind")
            if (kind == "text") {
                val text = String(data, StandardCharsets.UTF_8)
                if (maxOf(data.size, text.length * 2) > DroplineConstants.MAX_STORED_CLIPBOARD_BYTES) {
                    ack(false, "text too large for the phone clipboard")
                    return
                }
                callbacks.onClipboardText(peer.name, text)
                val preview = previewLine(text, 64)
                emitActivity(peer.name, ActivityKind.CLIPBOARD_RECEIVED, preview, "synced")
                ack(true)
            } else {
                ack(false, "image clipboard not yet supported")
            }
        }

        private fun onOpenUrl(msg: JSONObject) {
            val peer = trustedOrRefuse() ?: return
            val clean = validateOpenUrl(msg.optString("url"))
            if (clean == null) {
                ack(false, "invalid URL")
                return
            }
            callbacks.onOpenUrl(peer.name, clean)
            emitActivity(peer.name, ActivityKind.URL_RECEIVED, clean, "link")
            ack(true)
        }

        private fun onNotePush(msg: JSONObject) {
            val peer = trustedOrRefuse() ?: return
            val clean = msg.optString("text").trim()
            callbacks.onNote(peer.name, clean)
            emitActivity(peer.name, ActivityKind.NOTE_RECEIVED, clean, "note")
            ack(true)
        }
    }

    private fun pairResponse(accepted: Boolean, reason: String?) = advertisedIps().let { ips ->
        DroplineProtocol.pairResponse(
            accepted = accepted,
            name = _config.value.deviceName,
            os = OsKind.ANDROID,
            port = listeningPort,
            lanIp = ips.lanIp,
            tailscaleIp = ips.tailscaleIp,
            magicDns = null,
            reason = reason,
        )
    }

    private suspend fun awaitApproval(req: PendingRequest): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingDeferreds[req.id] = deferred
        _pending.update { it + req }
        val accepted = withTimeoutOrNull(60_000L) { deferred.await() } ?: false
        pendingDeferreds.remove(req.id)
        _pending.update { list -> list.filterNot { it.id == req.id } }
        return accepted
    }

    private fun saveTrustedPeer(peer: TrustedPeer) {
        synchronized(lock) {
            val key = peer.fingerprint.lowercase(Locale.ROOT)
            val prev = trustedByFp[key]
            trustedByFp[key] = if (prev != null) {
                peer.copy(
                    lanIp = peer.lanIp ?: prev.lanIp,
                    directIp = peer.directIp ?: prev.directIp,
                    tailscaleIp = peer.tailscaleIp ?: prev.tailscaleIp,
                    magicDns = peer.magicDns ?: prev.magicDns,
                )
            } else {
                peer
            }
            storage.savePeers(trustedByFp.values.toList())
        }
        publishMergedPeers()
    }

    private fun resolveEndpoints(peerFp: String): Pair<String, List<PeerEndpoint>> {
        val key = peerFp.lowercase(Locale.ROOT)
        val merged = _peers.value.firstOrNull { it.fingerprint.equals(key, ignoreCase = true) }
            ?: throw IllegalStateException("Peer not found")
        if (merged.endpoints.isEmpty()) throw IllegalStateException("No known address for ${merged.name}")
        return merged.name to merged.endpoints
    }

    private fun publishMergedPeers() {
        val list = synchronized(lock) {
            val map = linkedMapOf<String, DiscoveredPeer>()
            for ((k, tp) in trustedByFp) {
                map[k] = DiscoveredPeer(
                    deviceId = tp.deviceId,
                    name = tp.name,
                    os = tp.os,
                    fingerprint = tp.fingerprint,
                    endpoints = tp.endpoints(),
                    paired = true,
                    online = false,
                    lastSeenMs = tp.pairedAtMs,
                )
            }
            for ((k, d) in liveByFp) {
                val existing = map[k]
                if (existing != null) {
                    val eps = existing.endpoints.toMutableList()
                    for (ep in d.endpoints) {
                        if (eps.none { it.host == ep.host && it.port == ep.port }) eps.add(ep)
                    }
                    map[k] = existing.copy(
                        name = d.name,
                        os = d.os,
                        endpoints = eps,
                        online = d.online,
                        lastSeenMs = maxOf(existing.lastSeenMs, d.lastSeenMs),
                    )
                } else {
                    map[k] = d
                }
            }
            map.values.sortedWith(
                compareByDescending<DiscoveredPeer> { it.online }
                    .thenByDescending { it.paired }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            )
        }
        _peers.value = list
    }

    private fun emitActivity(
        peerName: String,
        kind: ActivityKind,
        summary: String,
        detail: String,
        locations: List<String> = emptyList(),
    ) {
        val item = ActivityItem(
            id = nextId.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            peerName = peerName,
            kind = kind,
            summary = summary,
            detail = detail,
            locations = locations,
        )
        _activity.update { (listOf(item) + it).take(120) }
    }

    companion object {
        private const val MAX_INBOUND_CONNECTIONS = 16
        private const val PEER_STALE_MS = 90_000L
        private const val BACKUP_CONFIRM_TIMEOUT_MS = 10 * 60_000L
        private const val FAILURE_REASON_TIMEOUT_MS = 2_000L
        private const val DISCARD_TIMEOUT_MS = 5_000
    }
}
