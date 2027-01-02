package io.github.novakr12.dropline.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import kotlin.coroutines.resumeWithException

/**
 * Everything [DroplineEngine] sends to a peer: pairing, file transfer, clipboard/URL/note pushes.
 * Shared state is read and written through [host].
 */
internal class DroplineOutbound(private val host: DroplineEngine) {

    private fun connectVerified(peerFp: String, guard: SocketGuard): Triple<String, SSLSocket, LinkKind> {
        val (peerName, endpoints) = host.resolveEndpoints(peerFp)
        val (sock, link, _) = DroplineTls.connectToEndpoints(endpoints, host.sslContext, peerFp, guard::track)
        return Triple(peerName, sock, link)
    }

    suspend fun sendToPaired(
        peerFp: String,
        opName: String,
        stop: Job = Job(),
        write: (OutputStream) -> Unit,
    ): Pair<String, LinkKind> {
        check(host.isTrusted(peerFp)) { "Pair with this device first" }
        val guard = SocketGuard(host.stallTimeoutMs, stop)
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
                    val (hostName, port) = parseHostPort(trimmed)
                        ?: throw IllegalArgumentException("Invalid host:port")
                    Triple(listOf(PeerEndpoint(hostName, port, LinkKind.DIRECT)), null, null)
                }

                val label = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: uriName ?: trimmed
                host.publishPairProgress(
                    PairProgress(
                        target = label,
                        peerFp = expectedFp,
                        stage = PairStage.CONNECTING,
                        sasCode = null,
                    )
                )

                val (sock, link, peerFp) = DroplineTls.connectToEndpoints(endpoints, host.sslContext, expectedFp)
                sock.use {
                    val alreadyTrusted = host.isTrusted(peerFp)
                    val nonce = DeviceIdentity.randomNonce()
                    val ips = host.advertisedIps()
                    val req = DroplineProtocol.pairRequest(
                        name = host.config.value.deviceName,
                        os = OsKind.ANDROID,
                        port = host.listeningPort,
                        lanIp = ips.lanIp,
                        tailscaleIp = ips.tailscaleIp,
                        magicDns = null,
                        commitment = DeviceIdentity.pairCommitment(host.identity.fingerprint, peerFp, nonce),
                    )
                    DroplineProtocol.writeEnvelope(it.outputStream, req)
                    it.soTimeout = 10_000
                    val peerNonce = try {
                        val reply = DroplineProtocol.readEnvelope(it.inputStream)
                        DroplineProtocol.optNonEmpty(reply, "reason")?.let { reason -> throw IllegalStateException(reason) }
                        reply
                            .takeIf { m -> m.optString("type") == "pair_nonce" }
                            ?.let { m -> DroplineProtocol.optNonEmpty(m, "nonce") }
                    } catch (_: SocketTimeoutException) {
                        null
                    } ?: throw IllegalStateException("No pairing reply; update Dropline on the other device")
                    val code = DeviceIdentity.sasCode(host.identity.fingerprint, peerFp, nonce, peerNonce)
                    DroplineProtocol.writeEnvelope(it.outputStream, DroplineProtocol.pairNonce(nonce))
                    host.publishPairProgress(
                        PairProgress(
                            target = label,
                            peerFp = peerFp,
                            stage = PairStage.WAITING_FOR_APPROVAL,
                            sasCode = code,
                        )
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
                        host.publishPairProgress(null)
                        val confirmed = host.awaitApproval(
                            PendingRequest(
                                id = host.nextId.getAndIncrement(),
                                peerName = peerName,
                                peerOs = OsKind.parse(resp.optString("os")),
                                peerFp = peerFp,
                                sasCode = code,
                                kind = PendingKind.ConfirmPair,
                            )
                        )
                        if (!confirmed.accepted) throw IllegalStateException("Pairing cancelled: code not confirmed")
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
                    host.saveTrustedPeer(trusted, replaceStale = true)
                    host.emitActivity(peerName, ActivityKind.PAIRED, "Paired via ${link.label}", "SAS $code")
                    host.callbacks.onPaired(peerName)
                    trusted to code
                }
            } finally {
                host.publishPairProgress(null)
            }
        }

    suspend fun sendFiles(
        peerFp: String,
        files: List<OutgoingFile>,
        backup: Boolean,
        batch: Batch?,
        stop: Job,
        report: (TransferProgress) -> Unit,
    ): List<String> = withContext(Dispatchers.IO) {
        require(files.isNotEmpty()) { "No files selected" }
        if (backup && !host.isTrusted(peerFp)) {
            throw PeerRefusedException("Pair with this device first")
        }
        val (peerName, _) = host.resolveEndpoints(peerFp)
        val transferId = nextTransferId()
        val cancelJob = Job()
        val stopHandle = stop.invokeOnCompletion { cancelJob.cancel() }
        val userCancelled = AtomicBoolean(false)
        host.registerTransferCancel(transferId) {
            userCancelled.set(true)
            cancelJob.cancel()
        }
        val guard = SocketGuard(host.stallTimeoutMs, cancelJob)
        try {
            guard.run { sendFilesInner(peerFp, files, transferId, peerName, backup, batch, guard, report) }
        } catch (e: StoppedException) {
            if (userCancelled.get() && !backup) {
                report(
                    TransferProgress(
                        transferId, peerName, TransferDirection.SEND, "", 0, files.size,
                        0L, 0L, finished = true, error = "Transfer cancelled",
                    )
                )
            } else {
                host.removeTransfer(transferId)
            }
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
        } finally {
            stopHandle.dispose()
            host.unregisterTransferCancel(transferId)
            cancelJob.cancel()
        }
    }

    private fun nextTransferId(): String =
        "${java.lang.Long.toHexString(System.currentTimeMillis())}-${host.nextId.getAndIncrement()}"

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

        // Known sizes let every file be read once: hashed while it streams. Streams of unknown
        // length still have to be probed and hashed before the offer is sent.
        val canStreamHashes = files.all { it.size != null && it.size >= 0L }
        var wireTransferId = transferId
        var probeConnection = !backup
        if (canStreamHashes) {
            try {
                sendWithStreamedHashes(peerFp, files, transferId, peerName, backup, batch, guard, report)
                    ?.let { return it }
            } catch (e: UnsendableFileException) {
                if (!e.retryWithoutSize) throw e
                // Reported size did not match the stream: measure and hash each file before re-offering.
            }
            // The first offer already went out on the wire, so use a fresh wire transfer id to
            // avoid colliding with the receiver's cleanup of the aborted attempt.
            wireTransferId = nextTransferId()
            probeConnection = false
        }
        return sendPreHashed(
            peerFp, files, transferId, wireTransferId, peerName, backup, batch, probeConnection, guard, report,
        )
    }

    /**
     * Offers [files] without their hashes and sends them in a single pass, hashing as they stream.
     * Returns `null` when the receiver is too old to verify streamed hashes: the files are then
     * hashed up front and offered again.
     */
    private suspend fun sendWithStreamedHashes(
        peerFp: String,
        files: List<OutgoingFile>,
        transferId: String,
        peerName: String,
        backup: Boolean,
        batch: Batch?,
        guard: SocketGuard,
        report: (TransferProgress) -> Unit,
    ): List<String>? {
        val metas = files.map { f ->
            val safeName = sanitizeRelPath(f.name) ?: throw UnsendableFileException("Invalid file name: ${f.name}")
            FileMeta(safeName, f.size!!, "")
        }
        val totalBytes = metas.sumOf { it.size }

        // Verify reachability before opening potentially slow cloud streams, then open the first
        // stream before offering so a slow cloud open does not trip the receiver's idle timeout.
        if (!backup) connectVerified(peerFp, guard).second.close()
        var firstStream: InputStream? = awaitStream(openStreamAsync(files.first()), guard)
        try {
            val (_, sock, link) = connectVerified(peerFp, guard)
            return sock.use {
                val out = guard.outputOf(it)
                it.soTimeout = 125_000 // The other side has 120 s to approve.
                val offer = DroplineProtocol.fileOffer(
                    transferId, metas, totalBytes, backup, batch, streamedHashes = true,
                )
                val accept = offerTransfer(it, out, offer)
                if (!accept.optBoolean("streamed_hashes", false)) return@use null

                val complete = awaitFileComplete(it, backup) { peerReply ->
                    val handedOff = firstStream
                    firstStream = null
                    val hashes = sendFileContents(
                        out, files, metas, transferId, peerName, guard, report, peerReply,
                        hash = true,
                        firstStream = handedOff,
                    )
                    DroplineProtocol.writeEnvelope(out, DroplineProtocol.fileDigests(transferId, hashes))
                    guard.allSent = true
                }
                finishTransfer(complete, transferId, peerName, metas, totalBytes, backup, link, report)
            }
        } finally {
            runCatching { firstStream?.close() }
        }
    }

    /**
     * Hashes every file before offering it: the only option when a file's length is unknown. Each
     * file is therefore read twice, once here and once while it is sent.
     */
    private suspend fun sendPreHashed(
        peerFp: String,
        files: List<OutgoingFile>,
        transferId: String,
        wireTransferId: String,
        peerName: String,
        backup: Boolean,
        batch: Batch?,
        probeConnection: Boolean,
        guard: SocketGuard,
        report: (TransferProgress) -> Unit,
    ): List<String> {
        if (probeConnection) connectVerified(peerFp, guard).second.close()

        val metas = mutableListOf<FileMeta>()
        var totalBytes = 0L
        for (f in files) {
            val safeName = sanitizeRelPath(f.name) ?: throw UnsendableFileException("Invalid file name: ${f.name}")
            val (size, sha) = f.openInput().use { DroplineProtocol.hashStream(it, guard::checkOpen) }
            totalBytes += size
            metas.add(FileMeta(safeName, size, sha))
        }

        val (_, sock, link) = connectVerified(peerFp, guard)
        return sock.use {
            val out = guard.outputOf(it)
            it.soTimeout = 125_000 // The other side has 120 s to approve.
            offerTransfer(it, out, DroplineProtocol.fileOffer(wireTransferId, metas, totalBytes, backup, batch))

            val complete = awaitFileComplete(it, backup) { peerReply ->
                sendFileContents(out, files, metas, transferId, peerName, guard, report, peerReply, hash = false)
                guard.allSent = true
            }
            finishTransfer(complete, transferId, peerName, metas, totalBytes, backup, link, report)
        }
    }

    /** Sends one `file_offer` and returns the peer's `file_accept`, or throws when it declined. */
    private fun offerTransfer(sock: SSLSocket, out: OutputStream, offer: JSONObject): JSONObject {
        val offerBytes = offer.toString().toByteArray(StandardCharsets.UTF_8).size
        check(offerBytes <= DroplineConstants.MAX_TRUSTED_ENVELOPE_BYTES) {
            "Too many files for one transfer; send fewer at a time"
        }
        val accept = try {
            DroplineProtocol.writeEnvelope(out, offer)
            DroplineProtocol.readEnvelope(sock.inputStream)
        } catch (e: IOException) {
            if (offerBytes <= DroplineConstants.MAX_ENVELOPE_BYTES) throw e
            throw IOException("${e.message} (an older Dropline there can't take this many files; update it)", e)
        }
        if (accept.optString("type") != "file_accept" || !accept.optBoolean("accepted", false)) {
            throw PeerRefusedException(DroplineProtocol.optNonEmpty(accept, "reason") ?: "Transfer declined")
        }
        return accept
    }

    /**
     * Runs [send] while a concurrent reader waits for the peer's verdict, so a receiver that stops
     * reading fails the send instead of hanging it.
     */
    private suspend fun awaitFileComplete(
        sock: SSLSocket,
        backup: Boolean,
        send: suspend (peerReply: Job) -> Unit,
    ): JSONObject = coroutineScope {
        sock.soTimeout = 0
        val reply = async {
            runCatching {
                DroplineProtocol.readEnvelope(sock.inputStream, DroplineConstants.MAX_TRUSTED_ENVELOPE_BYTES)
            }
        }
        try {
            val sendError = try {
                send(reply)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e
            }
            if (sendError is UnsendableFileException) throw sendError
            val patience = when {
                sendError != null -> FAILURE_REASON_TIMEOUT_MS
                backup -> BACKUP_CONFIRM_TIMEOUT_MS
                else -> host.confirmTimeoutMs
            }
            val answer = withTimeoutOrNull(patience) { reply.await() }
            answer?.getOrNull()
                ?: throw sendError
                    ?: answer?.exceptionOrNull()
                    ?: SocketTimeoutException("Timed out waiting for transfer confirmation")
        } finally {
            sock.close()
        }
    }

    /** Turns the peer's `file_complete` into the saved paths plus the final progress and activity. */
    private fun finishTransfer(
        complete: JSONObject,
        transferId: String,
        peerName: String,
        metas: List<FileMeta>,
        totalBytes: Long,
        backup: Boolean,
        link: LinkKind,
        report: (TransferProgress) -> Unit,
    ): List<String> {
        if (complete.optString("type") != "file_complete" || !complete.optBoolean("ok", false)) {
            throw PeerRefusedException(DroplineProtocol.optNonEmpty(complete, "reason") ?: "Transfer failed on peer")
        }

        val savedArr = complete.optJSONArray("saved_paths")
        val saved = buildList {
            if (savedArr != null) {
                for (i in 0 until savedArr.length()) add(savedArr.optString(i))
            }
        }
        if (backup) return saved
        report(
            TransferProgress(
                transferId, peerName, TransferDirection.SEND, "", metas.size, metas.size,
                totalBytes, totalBytes, finished = true,
            )
        )
        val summary = if (metas.size == 1) metas[0].relPath else "${metas.size} files"
        host.emitActivity(peerName, ActivityKind.FILE_SENT, summary, "${formatBytes(totalBytes)} via ${link.label}")
        return saved
    }

    private fun openStreamAsync(file: OutgoingFile): CompletableFuture<Result<InputStream>> =
        CompletableFuture.supplyAsync({ runCatching { file.openInput() } }, Dispatchers.IO.asExecutor())

    /**
     * Waits for an asynchronously opened stream while staying responsive to local stop requests
     * and peer failures. If abandoned before completion, the late-opened stream is closed so no
     * file descriptor leaks.
     */
    private suspend fun awaitStream(
        future: CompletableFuture<Result<InputStream>>,
        guard: SocketGuard,
        peerReply: Job? = null,
    ): InputStream {
        guard.checkOpen()
        if (peerReply?.isCompleted == true) error("Peer stopped receiving")
        val result = suspendCancellableCoroutine<Result<InputStream>> { cont ->
            val claimed = AtomicBoolean(false)
            val stopHandle = guard.onStop {
                if (claimed.compareAndSet(false, true)) cont.resumeWithException(StoppedException())
            }
            val peerHandle = peerReply?.invokeOnCompletion {
                if (claimed.compareAndSet(false, true)) {
                    cont.resumeWithException(IllegalStateException("Peer stopped receiving"))
                }
            }
            future.whenComplete { res, err ->
                stopHandle.dispose()
                peerHandle?.dispose()
                val value = res ?: Result.failure(err ?: IOException("Failed to open file"))
                if (claimed.compareAndSet(false, true)) {
                    cont.resume(value) { _, v, _ -> runCatching { v.getOrNull()?.close() } }
                } else {
                    runCatching { value.getOrNull()?.close() }
                }
            }
            cont.invokeOnCancellation {
                stopHandle.dispose()
                peerHandle?.dispose()
                claimed.set(true)
            }
        }
        if (guard.isStopped) {
            runCatching { result.getOrNull()?.close() }
            throw StoppedException()
        }
        return result.getOrThrow()
    }

    /**
     * Streams every file of the transfer exactly once, reporting progress as the bytes go out.
     * With [hash] set the per-file SHA-256 values are collected on the way and returned, and the
     * next file is opened while the current one streams so at most two streams stay open at once.
     */
    private suspend fun sendFileContents(
        out: OutputStream,
        files: List<OutgoingFile>,
        metas: List<FileMeta>,
        transferId: String,
        peerName: String,
        guard: SocketGuard,
        report: (TransferProgress) -> Unit,
        peerReply: Job,
        hash: Boolean,
        firstStream: InputStream? = null,
    ): List<String> {
        val totalBytes = metas.sumOf { it.size }
        val hashes = mutableListOf<String>()
        var bytesDone = 0L
        var currentStream: InputStream? = firstStream
        var nextFuture: CompletableFuture<Result<InputStream>>? = null
        try {
            for ((idx, f) in files.withIndex()) {
                val input = currentStream ?: f.openInput()
                currentStream = null
                if (hash && idx + 1 < files.size) {
                    nextFuture = openStreamAsync(files[idx + 1])
                }
                val meta = metas[idx]
                var localDone = 0L
                var lastEmit = 0L
                val onChunk: (Long) -> Unit = { chunk ->
                    check(!peerReply.isCompleted) { "Peer stopped receiving" }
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
                input.use { stream ->
                    if (hash) {
                        hashes.add(DroplineProtocol.sendStreamHashing(out, stream, meta.size, onChunk))
                    } else {
                        DroplineProtocol.sendStream(out, stream, meta.size, onChunk)
                    }
                }
                bytesDone += meta.size
                val pending = nextFuture
                if (pending != null) {
                    nextFuture = null
                    currentStream = awaitStream(pending, guard, peerReply)
                }
            }
        } finally {
            runCatching { currentStream?.close() }
            nextFuture?.whenComplete { res, _ -> runCatching { res?.getOrNull()?.close() } }
        }
        return hashes
    }

    private companion object {
        const val BACKUP_CONFIRM_TIMEOUT_MS = 10 * 60_000L
        const val FAILURE_REASON_TIMEOUT_MS = 2_000L
    }
}
