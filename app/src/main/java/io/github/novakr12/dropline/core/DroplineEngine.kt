package io.github.novakr12.dropline.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * A file to send. [size] is the length in bytes when it is already known (files, MediaStore
 * entries): the engine then streams the file once and hashes it on the way. Leave it `null` for
 * generated streams of unknown length, which are probed and hashed before the offer instead.
 */
data class OutgoingFile(
    val name: String,
    val size: Long? = null,
    val openInput: () -> InputStream,
)

interface ReceivedFileHandle {
    val output: OutputStream
    val location: String
    fun commit()
    fun abort()
}

internal enum class ApprovalOutcome {
    ACCEPTED,
    DECLINED,
    TIMED_OUT,
    BUSY,
    PEER_DISCONNECTED,
}

/**
 * The user's answer to a pending prompt: [customTreeUri] is set when they picked a destination
 * folder through "Save to…", otherwise the receiver's default folder is used.
 */
internal data class ApprovalResult(
    val outcome: ApprovalOutcome,
    val customTreeUri: String? = null,
) {
    val accepted: Boolean get() = outcome == ApprovalOutcome.ACCEPTED
}

interface DroplineCallbacks {
    fun createReceivedFile(
        receiveId: Long,
        index: Int,
        relPath: String,
        customTreeUri: String? = null,
    ): ReceivedFileHandle
    fun onClipboardText(peerName: String, text: String)
    fun onOpenUrl(peerName: String, url: String)
    fun onNote(peerName: String, text: String)
    fun onFileReceived(peerName: String, summary: String, locations: List<String>)
    fun onReceiveFailed(peerName: String, reason: String) {}
    fun onPaired(peerName: String)
}

class DroplineEngine(
    storageDir: File,
    defaultDeviceName: String,
    internal val callbacks: DroplineCallbacks,
    private val bindHost: String = "0.0.0.0",
    private val portOverride: Int? = null,
    private val networkIpProvider: () -> NetworkIps = ::detectNetworkIps,
    internal val stallTimeoutMs: Long = 30_000L,
    internal val confirmTimeoutMs: Long = 65_000L,
) {
    val storage = PeerStorage(storageDir)
    val identity: DeviceIdentity = DeviceIdentity.loadOrCreate(storageDir)
    internal val sslContext: SSLContext = DroplineTls.createSslContext(identity)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connSemaphore = Semaphore(MAX_INBOUND_CONNECTIONS)

    @Volatile
    private var serverSocket: SSLServerSocket? = null
    private var acceptJob: Job? = null

    private val lock = Any()
    private val transferLock = Any()
    internal val nextId = AtomicLong(1)
    private val trustedByFp = linkedMapOf<String, TrustedPeer>()
    private val liveByFp = linkedMapOf<String, DiscoveredPeer>()
    private val liveEndpointSeenMs = mutableMapOf<String, MutableMap<Pair<String, Int>, Long>>()
    private val pendingDeferreds = ConcurrentHashMap<Long, CompletableDeferred<ApprovalResult>>()
    private val activeTransferCancels = ConcurrentHashMap<String, () -> Unit>()

    internal fun registerTransferCancel(transferId: String, cancel: () -> Unit) {
        activeTransferCancels[transferId] = cancel
    }

    internal fun unregisterTransferCancel(transferId: String) {
        activeTransferCancels.remove(transferId)
    }

    fun cancelTransfer(transferId: String): Boolean {
        val cancel = activeTransferCancels[transferId] ?: return false
        cancel()
        return true
    }

    /** Fingerprints of the peers with a prompt on screen; guarded by [lock]. */
    private val awaitingFps = mutableSetOf<String>()

    private val _config = MutableStateFlow(storage.loadConfig(defaultDeviceName))
    val config: StateFlow<AppConfig> = _config.asStateFlow()

    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers.asStateFlow()

    private val _pending = MutableStateFlow<List<PendingRequest>>(emptyList())
    val pending: StateFlow<List<PendingRequest>> = _pending.asStateFlow()

    private val _pairProgress = MutableStateFlow<PairProgress?>(null)
    val pairProgress: StateFlow<PairProgress?> = _pairProgress.asStateFlow()

    private val _transfers = MutableStateFlow<Map<String, TransferProgress>>(emptyMap())
    val transfers: StateFlow<Map<String, TransferProgress>> = _transfers.asStateFlow()

    private val _transfer = MutableStateFlow<TransferProgress?>(null)
    val transfer: StateFlow<TransferProgress?> = _transfer.asStateFlow()

    private val _activity = MutableStateFlow<List<ActivityItem>>(emptyList())
    val activity: StateFlow<List<ActivityItem>> = _activity.asStateFlow()

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    private val inbound = DroplineInbound(this)
    private val outbound = DroplineOutbound(this)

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
                            inbound.handleConnection(client)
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
            d.complete(ApprovalResult(ApprovalOutcome.DECLINED))
        }
        pendingDeferreds.clear()
        _pending.value = emptyList()
    }

    fun clearTransfer() {
        synchronized(transferLock) {
            val activeOnly = LinkedHashMap<String, TransferProgress>()
            for ((id, item) in _transfers.value) {
                if (!item.finished) activeOnly[id] = item
            }
            _transfers.value = activeOnly
            _transfer.value = selectDisplayedTransfer(activeOnly, null)
        }
    }

    /** Updates config and returns true if the device name changed (caller should restart NSD). */
    fun updateConfig(cfg: AppConfig, quiet: Boolean = false): Boolean {
        val prev = _config.value
        val nameChanged = prev.deviceName != cfg.deviceName
        val portChanged = prev.port != cfg.port && portOverride == null
        _config.value = cfg
        try {
            storage.saveConfig(cfg)
        } catch (_: IOException) {
            _notices.tryEmit("Couldn't save settings. The phone's storage may be full.")
            return nameChanged
        }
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

    internal fun advertisedIps(): NetworkIps {
        if (bindHost == "127.0.0.1" || bindHost == "localhost") {
            return NetworkIps(lanIp = bindHost, tailscaleIp = null)
        }
        return networkIpProvider()
    }

    fun respondRequest(id: Long, accept: Boolean) {
        val outcome = if (accept) ApprovalOutcome.ACCEPTED else ApprovalOutcome.DECLINED
        pendingDeferreds.remove(id)?.complete(ApprovalResult(outcome))
        _pending.update { list -> list.filterNot { it.id == id } }
    }

    /**
     * Accepts [id] and stores what arrives in the SAF tree [treeUri] the user picked. Returns false
     * when the request is no longer waiting for an answer.
     */
    fun respondRequestTo(id: Long, treeUri: String): Boolean {
        val answered = pendingDeferreds.remove(id)
            ?.complete(ApprovalResult(ApprovalOutcome.ACCEPTED, treeUri))
            ?: false
        _pending.update { list -> list.filterNot { it.id == id } }
        return answered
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
            val seenMap = liveEndpointSeenMs.getOrPut(key) { mutableMapOf() }
            val epKey = endpoint.host to endpoint.port
            if (existing != null && existing.online) {
                seenMap[epKey] = now
                seenMap.entries.removeAll { (k, ts) -> k != epKey && now - ts > ENDPOINT_STALE_MS }
                val eps = existing.endpoints
                    .filter { (it.host to it.port) in seenMap && !(it.host == endpoint.host && it.port == endpoint.port) }
                    .toMutableList()
                eps.add(endpoint)
                liveByFp[key] = existing.copy(
                    name = name,
                    os = os,
                    endpoints = eps,
                    paired = trustedByFp.containsKey(key),
                    online = true,
                    lastSeenMs = now,
                )
            } else {
                seenMap.clear()
                seenMap[epKey] = now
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
            liveEndpointSeenMs.remove(key)
            val keptEndpoints = if (trustedByFp.containsKey(key)) emptyList() else existing.endpoints
            liveByFp[key] = existing.copy(online = false, endpoints = keptEndpoints)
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
            liveEndpointSeenMs.remove(key)
            val keptEndpoints = if (trustedByFp.containsKey(key)) emptyList() else existing.endpoints
            liveByFp[key] = existing.copy(online = false, endpoints = keptEndpoints)
            true
        }
        if (changed) publishMergedPeers()
    }

    fun trustedPeersSnapshot(): List<TrustedPeer> = synchronized(lock) {
        trustedByFp.values.toList()
    }

    fun unpair(fingerprint: String) {
        val key = fingerprint.lowercase(Locale.ROOT)
        val saved = synchronized(lock) {
            trustedByFp.remove(key)
            val live = liveByFp[key]
            if (live != null) liveByFp[key] = live.copy(paired = false)
            try {
                storage.savePeers(trustedByFp.values.toList())
                true
            } catch (_: IOException) {
                false
            }
        }
        publishMergedPeers()
        _notices.tryEmit(
            if (saved) "Device unpaired" else "Unpaired only until restart. The phone's storage may be full."
        )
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
                                    val replyPort = reply.optInt("port", ep.port).takeIf { p -> p in 1..65535 } ?: ep.port
                                    recordDiscoveredPeer(
                                        deviceId = reply.optString("device_id", tp.deviceId),
                                        name = reply.optString("name", tp.name),
                                        os = OsKind.parse(reply.optString("os")),
                                        fingerprint = fp,
                                        endpoint = PeerEndpoint(ep.host, replyPort, link),
                                    )
                                    updateTrustedPeerFromHello(fp, reply, it.inetAddress?.hostAddress)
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

    suspend fun pairTarget(target: String, displayName: String? = null): Pair<TrustedPeer, String> =
        outbound.pairTarget(target, displayName)

    suspend fun sendFiles(
        peerFp: String,
        files: List<OutgoingFile>,
        backup: Boolean = false,
        batch: Batch? = null,
        stop: Job = Job(),
        report: (TransferProgress) -> Unit = { publishTransfer(it) },
    ): List<String> = outbound.sendFiles(peerFp, files, backup, batch, stop, report)

    suspend fun sendClipboardText(peerFp: String, text: String): LinkKind = withContext(Dispatchers.IO) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        require(bytes.isNotEmpty()) { "Clipboard is empty" }
        require(bytes.size <= DroplineConstants.MAX_CLIPBOARD_BYTES) { "Clipboard exceeds 16 MB" }
        val (peerName, link) = outbound.sendToPaired(peerFp, "Clipboard push") {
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
        emitActivity(peerName, ActivityKind.CLIPBOARD_SENT, preview, "via ${link.label}", fullText = text.take(131_072))
        link
    }

    suspend fun sendUrl(peerFp: String, url: String, stop: Job = Job()): LinkKind = withContext(Dispatchers.IO) {
        val clean = validateOpenUrl(url) ?: throw IllegalArgumentException("Only http:// and https:// URLs are allowed")
        val (peerName, link) = outbound.sendToPaired(peerFp, "URL push", stop) {
            DroplineProtocol.writeEnvelope(it, DroplineProtocol.openUrl(clean))
        }
        emitActivity(peerName, ActivityKind.URL_SENT, clean, "via ${link.label}", fullText = clean.take(131_072))
        link
    }

    suspend fun sendNote(peerFp: String, text: String, stop: Job = Job()): LinkKind = withContext(Dispatchers.IO) {
        val clean = text.trim()
        require(clean.isNotEmpty()) { "Note is empty" }
        val (peerName, link) = outbound.sendToPaired(peerFp, "Note push", stop) {
            DroplineProtocol.writeEnvelope(it, DroplineProtocol.notePush(clean))
        }
        emitActivity(peerName, ActivityKind.NOTE_SENT, clean, "via ${link.label}", fullText = clean.take(131_072))
        link
    }

    // --- State shared with the inbound/outbound helpers -------------------------------

    internal fun trustedPeer(fingerprint: String): TrustedPeer? =
        synchronized(lock) { trustedByFp[fingerprint.lowercase(Locale.ROOT)] }

    internal fun isTrusted(fingerprint: String): Boolean =
        synchronized(lock) { trustedByFp.containsKey(fingerprint.lowercase(Locale.ROOT)) }

    /**
     * Updates a trusted peer's persisted metadata from a verified `hello` message when anything
     * changed, keeping the peer reachable after port, name, or network changes across restarts.
     */
    internal fun updateTrustedPeerFromHello(
        fingerprint: String,
        msg: JSONObject,
        remoteHost: String?,
    ) {
        val key = fingerprint.lowercase(Locale.ROOT)
        val changed = synchronized(lock) {
            val current = trustedByFp[key] ?: return@synchronized false
            val name = DroplineProtocol.optNonEmpty(msg, "name") ?: current.name
            val os = OsKind.parse(msg.optString("os")).takeIf { it != OsKind.UNKNOWN } ?: current.os
            val port = msg.optInt("port", current.port).takeIf { it in 1..65535 } ?: current.port
            val lanIp = DroplineProtocol.optNonEmpty(msg, "lan_ip") ?: current.lanIp
            val tsIp = DroplineProtocol.optNonEmpty(msg, "tailscale_ip") ?: current.tailscaleIp
            val magicDns = DroplineProtocol.optNonEmpty(msg, "magic_dns") ?: current.magicDns
            val directHost = remoteHost?.takeIf { it.isNotBlank() && it != tsIp }
            val updated = current.copy(
                name = name,
                os = os,
                port = port,
                lanIp = lanIp,
                tailscaleIp = tsIp,
                magicDns = magicDns,
            ).rememberAddress(directHost)
            if (updated == current) return@synchronized false
            trustedByFp[key] = updated
            try {
                storage.savePeers(trustedByFp.values.toList())
            } catch (_: IOException) {
            }
            true
        }
        if (changed) publishMergedPeers()
    }

    internal fun rollbackFailedPairing(fingerprint: String) {
        val key = fingerprint.lowercase(Locale.ROOT)
        val removed = synchronized(lock) {
            if (trustedByFp.remove(key) == null) return@synchronized false
            val live = liveByFp[key]
            if (live != null) liveByFp[key] = live.copy(paired = false)
            try {
                storage.savePeers(trustedByFp.values.toList())
            } catch (_: IOException) {
            }
            true
        }
        if (removed) publishMergedPeers()
    }

    internal fun publishPairProgress(progress: PairProgress?) {
        _pairProgress.value = progress
    }

    internal fun publishTransfer(progress: TransferProgress?) {
        if (progress == null) {
            clearTransfer()
            return
        }
        synchronized(transferLock) {
            val updated = LinkedHashMap<String, TransferProgress>()
            for ((id, item) in _transfers.value) {
                if (id == progress.transferId) continue
                // Keep all active transfers; keep at most one finished entry so the map stays bounded.
                if (!item.finished || !progress.finished) updated[id] = item
            }
            updated[progress.transferId] = progress
            _transfers.value = updated
            _transfer.value = selectDisplayedTransfer(updated, _transfer.value?.transferId)
        }
    }

    internal fun removeTransfer(transferId: String) {
        synchronized(transferLock) {
            if (transferId !in _transfers.value) return
            val updated = LinkedHashMap(_transfers.value)
            updated.remove(transferId)
            _transfers.value = updated
            _transfer.value = selectDisplayedTransfer(updated, _transfer.value?.transferId)
        }
    }

    private fun selectDisplayedTransfer(
        all: Map<String, TransferProgress>,
        currentId: String?,
    ): TransferProgress? {
        if (all.isEmpty()) return null
        val current = currentId?.let { all[it] }
        if (current != null && !current.finished) return current
        return all.values.firstOrNull { !it.finished } ?: all.values.lastOrNull()
    }

    /**
     * True while another prompt could be queued: room below [MAX_PENDING_APPROVALS] and no prompt
     * for that device already open.
     */
    internal fun canAcceptApproval(peerFp: String): Boolean = synchronized(lock) {
        hasApprovalRoomLocked(peerFp.lowercase(Locale.ROOT))
    }

    /** Must be called while holding [lock]. */
    private fun hasApprovalRoomLocked(key: String): Boolean =
        awaitingFps.size < MAX_PENDING_APPROVALS && key !in awaitingFps

    /**
     * Shows [req] and waits for the user's answer. Returns a refusal straight away when the prompt
     * queue is full or that device already has a prompt open, so an unauthenticated peer cannot
     * flood the screen with pairing requests.
     *
     * File offers get longer than pairing prompts because the user may browse folders for a while
     * after tapping "Save to…". When [watchPeer] is supplied it runs concurrently to withdraw the
     * prompt immediately if the remote connection drops.
     */
    internal suspend fun awaitApproval(
        req: PendingRequest,
        watchPeer: (suspend (onPeerGone: () -> Unit) -> Unit)? = null,
    ): ApprovalResult {
        val key = req.peerFp.lowercase(Locale.ROOT)
        val admitted = synchronized(lock) {
            val room = hasApprovalRoomLocked(key)
            if (room) awaitingFps.add(key)
            room
        }
        if (!admitted) return ApprovalResult(ApprovalOutcome.BUSY)
        val deferred = CompletableDeferred<ApprovalResult>()
        val peerGone = AtomicBoolean(false)
        val timeoutMs = if (req.kind is PendingKind.FileOffer) FILE_OFFER_APPROVAL_MS else APPROVAL_MS
        try {
            pendingDeferreds[req.id] = deferred
            _pending.update { it + req }
            val result = coroutineScope {
                val watcher = watchPeer?.let { watch ->
                    launch(Dispatchers.IO) {
                        watch {
                            peerGone.set(true)
                            deferred.complete(ApprovalResult(ApprovalOutcome.PEER_DISCONNECTED))
                        }
                    }
                }
                try {
                    withTimeoutOrNull(timeoutMs) { deferred.await() }
                        ?: ApprovalResult(ApprovalOutcome.TIMED_OUT)
                } finally {
                    watcher?.cancel()
                    withContext(NonCancellable) { watcher?.join() }
                }
            }
            return if (peerGone.get()) ApprovalResult(ApprovalOutcome.PEER_DISCONNECTED) else result
        } finally {
            synchronized(lock) { awaitingFps.remove(key) }
            pendingDeferreds.remove(req.id)
            _pending.update { list -> list.filterNot { it.id == req.id } }
        }
    }

    /**
     * Stores [peer] as a trust anchor. With [replaceStale] set, any older entry that looks like the
     * same device reinstalled (same name and OS, shared address, but a different fingerprint) is
     * dropped first, so pairing the new install does not leave two entries for one device behind.
     */
    internal fun saveTrustedPeer(peer: TrustedPeer, replaceStale: Boolean = false) {
        synchronized(lock) {
            val key = peer.fingerprint.lowercase(Locale.ROOT)
            if (replaceStale) {
                val stale = trustedByFp.entries
                    .filter { (fp, existing) ->
                        !fp.equals(key, ignoreCase = true) && isReinstalledPeer(existing, peer)
                    }
                    .map { it.key }
                for (old in stale) {
                    trustedByFp.remove(old)
                    liveByFp.remove(old)
                }
            }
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

    /**
     * True when [existing] is most likely the same device as [peer] before a reinstall: same OS,
     * same displayed name and at least one address in common, but a new TLS fingerprint.
     */
    private fun isReinstalledPeer(existing: TrustedPeer, peer: TrustedPeer): Boolean {
        if (existing.os != peer.os) return false
        if (existing.port != peer.port) return false
        if (!existing.name.trim().equals(peer.name.trim(), ignoreCase = true)) return false
        val addresses = peerAddresses(peer)
        if (addresses.isEmpty()) return false
        return peerAddresses(existing).any { it in addresses }
    }

    /** The non-blank addresses [peer] can be reached at, lowercased for comparison. */
    private fun peerAddresses(peer: TrustedPeer): Set<String> =
        listOf(peer.lanIp, peer.directIp, peer.tailscaleIp, peer.magicDns)
            .mapNotNull { it?.trim() }
            .filter { it.isNotEmpty() }
            .mapTo(mutableSetOf()) { it.lowercase(Locale.ROOT) }

    internal fun resolveEndpoints(peerFp: String): Pair<String, List<PeerEndpoint>> {
        val key = peerFp.lowercase(Locale.ROOT)
        val merged = _peers.value.firstOrNull { it.fingerprint.equals(key, ignoreCase = true) }
            ?: throw IllegalStateException("Peer not found")
        if (merged.endpoints.isEmpty()) throw IllegalStateException("No known address for ${merged.name}")
        return merged.name to merged.endpoints
    }

    internal fun emitActivity(
        peerName: String,
        kind: ActivityKind,
        summary: String,
        detail: String,
        locations: List<String> = emptyList(),
        fullText: String? = null,
    ) {
        val item = ActivityItem(
            id = nextId.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            peerName = peerName,
            kind = kind,
            summary = summary,
            detail = detail,
            locations = locations,
            fullText = fullText,
        )
        _activity.update { (listOf(item) + it).take(120) }
    }

    private fun publishMergedPeers() {
        synchronized(lock) {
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
            _peers.value = map.values.sortedWith(
                compareByDescending<DiscoveredPeer> { it.online }
                    .thenByDescending { it.paired }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            )
        }
    }

    companion object {
        private const val MAX_INBOUND_CONNECTIONS = 16
        private const val MAX_PENDING_APPROVALS = 4
        private const val PEER_STALE_MS = 90_000L
        private const val ENDPOINT_STALE_MS = 5 * 60_000L
        private const val APPROVAL_MS = 60_000L
        private const val FILE_OFFER_APPROVAL_MS = 120_000L
    }
}
