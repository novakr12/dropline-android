package io.github.novakr12.dropline.core

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLSocket

/** Nothing (more) of the offer is kept; the message is the reason the sender is told. */
private class ReceiveFailedException(reason: String) : Exception(reason)

/**
 * Serves the connections [DroplineEngine] accepts: hellos, pairing handshakes, file offers and
 * clipboard/URL/note pushes. All shared state is read and written through [host].
 */
internal class DroplineInbound(private val host: DroplineEngine) {

    suspend fun handleConnection(socket: SSLSocket) {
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
        private val trusted = host.trustedPeer(peerFp)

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
            val ips = host.advertisedIps()
            val reply = DroplineProtocol.hello(
                deviceId = host.identity.deviceId,
                name = host.config.value.deviceName,
                os = OsKind.ANDROID,
                port = host.listeningPort,
                lanIp = ips.lanIp,
                tailscaleIp = ips.tailscaleIp,
                magicDns = null,
            )
            send(reply)
            val tsIp = DroplineProtocol.optNonEmpty(msg, "tailscale_ip")
            val kind = if (tsIp == remoteHost) LinkKind.TAILSCALE else LinkKind.LAN
            val peerPort = msg.optInt("port", DroplineConstants.DEFAULT_PORT)
                .takeIf { it in 1..65535 } ?: DroplineConstants.DEFAULT_PORT
            host.recordDiscoveredPeer(
                deviceId = msg.optString("device_id", peerFp.take(16)),
                name = msg.optString("name", remoteHost),
                os = OsKind.parse(msg.optString("os")),
                fingerprint = peerFp,
                endpoint = PeerEndpoint(remoteHost, peerPort, kind),
            )
            host.updateTrustedPeerFromHello(peerFp, msg, remoteHost)
        }

        private suspend fun watchSocketForClose(onClosed: () -> Unit) {
            val prevTimeout = sock.soTimeout
            try {
                sock.soTimeout = APPROVAL_POLL_MS
                while (currentCoroutineContext().isActive) {
                    try {
                        // The peer must not send bytes while waiting for our answer; EOF or unexpected data ends the prompt.
                        sock.inputStream.read()
                        onClosed()
                        return
                    } catch (_: SocketTimeoutException) {
                    } catch (_: IOException) {
                        onClosed()
                        return
                    }
                }
            } finally {
                runCatching { sock.soTimeout = prevTimeout }
            }
        }

        private suspend fun onPairRequest(msg: JSONObject) {
            // Refuse a flood before spending a nonce and an SAS on it; the user only ever sees
            // MAX_PENDING_APPROVALS prompts, and only one per device.
            if (!host.canAcceptApproval(peerFp)) {
                send(pairResponse(false, "busy with other pairing requests"))
                return
            }
            val name = msg.optString("name", remoteHost.ifBlank { "Device" })
            val os = OsKind.parse(msg.optString("os"))
            val port = msg.optInt("port", DroplineConstants.DEFAULT_PORT)
                .takeIf { it in 1..65535 } ?: DroplineConstants.DEFAULT_PORT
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
                DeviceIdentity.pairCommitment(peerFp, host.identity.fingerprint, peerNonce) != commitment
            ) {
                return
            }
            val code = DeviceIdentity.sasCode(peerFp, host.identity.fingerprint, peerNonce, nonce)

            val approval = host.awaitApproval(
                PendingRequest(
                    id = host.nextId.getAndIncrement(),
                    peerName = name,
                    peerOs = os,
                    peerFp = peerFp,
                    sasCode = code,
                    kind = PendingKind.Pair,
                ),
                watchPeer = ::watchSocketForClose,
            )
            when (approval.outcome) {
                ApprovalOutcome.PEER_DISCONNECTED -> return
                ApprovalOutcome.BUSY -> {
                    send(pairResponse(false, "busy with other pairing requests"))
                    return
                }
                ApprovalOutcome.DECLINED, ApprovalOutcome.TIMED_OUT -> {
                    send(pairResponse(false, "pairing declined"))
                    return
                }
                ApprovalOutcome.ACCEPTED -> {
                    host.saveTrustedPeer(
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
                        ).rememberAddress(remoteHost),
                        replaceStale = true,
                    )
                    try {
                        send(pairResponse(true, null))
                    } catch (e: IOException) {
                        if (trusted == null) host.rollbackFailedPairing(peerFp)
                        throw e
                    }
                    host.emitActivity(name, ActivityKind.PAIRED, "Paired", "SAS $code")
                    host.callbacks.onPaired(name)
                }
            }
        }

        private suspend fun onFileOffer(msg: JSONObject) {
            val transferId = msg.optString("transfer_id")
            val files = DroplineProtocol.parseFileList(msg.getJSONArray("files"))
            val totalBytes = msg.optLong("total_bytes")
            val streamedHashes = msg.optBoolean("streamed_hashes", false)
            val peerName = trusted?.name ?: remoteHost.ifBlank { "Device" }
            val approval = if (trusted != null && host.config.value.autoAcceptPaired) {
                ApprovalResult(ApprovalOutcome.ACCEPTED)
            } else {
                host.awaitApproval(
                    PendingRequest(
                        id = host.nextId.getAndIncrement(),
                        peerName = peerName,
                        peerOs = trusted?.os ?: OsKind.UNKNOWN,
                        peerFp = peerFp,
                        sasCode = "",
                        kind = PendingKind.FileOffer(transferId, files, totalBytes),
                    ),
                    watchPeer = ::watchSocketForClose,
                )
            }
            when (approval.outcome) {
                ApprovalOutcome.PEER_DISCONNECTED -> return
                ApprovalOutcome.BUSY -> {
                    send(DroplineProtocol.fileAccept(transferId, false, "busy with other requests", streamedHashes = false))
                    return
                }
                ApprovalOutcome.DECLINED, ApprovalOutcome.TIMED_OUT -> {
                    send(DroplineProtocol.fileAccept(transferId, false, "declined", streamedHashes = false))
                    return
                }
                ApprovalOutcome.ACCEPTED -> {
                    send(DroplineProtocol.fileAccept(transferId, true, null, streamedHashes = streamedHashes))
                }
            }

            val progress = TransferProgress(
                transferId, peerName, TransferDirection.RECEIVE,
                "", 0, files.size, 0L, totalBytes, finished = false,
            )
            val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
            val saved = try {
                coroutineScope {
                    // The receive loop only notices a cancel when bytes arrive; a silent sender is cut off.
                    val cutOff = launch(start = CoroutineStart.LAZY) {
                        delay(CANCEL_GRACE_MS)
                        runCatching { sock.close() }
                    }
                    host.registerTransferCancel(transferId) {
                        cancelled.set(true)
                        cutOff.start()
                    }
                    try {
                        if (streamedHashes) {
                            receiveStreamedHashes(transferId, files, progress, approval.customTreeUri, cancelled)
                        } else {
                            receiveFiles(files, progress, approval.customTreeUri, cancelled)
                        }
                    } finally {
                        host.unregisterTransferCancel(transferId)
                        cutOff.cancel()
                    }
                }
            } catch (e: ReceiveFailedException) {
                val reason = e.message ?: "receive error"
                host.callbacks.onReceiveFailed(peerName, reason)
                runCatching { send(DroplineProtocol.fileComplete(transferId, false, emptyList(), reason)) }
                runCatching { discardIncoming() }
                return
            }
            host.publishTransfer(
                progress.copy(
                    filesDone = files.size,
                    bytesDone = files.sumOf { it.size },
                    finished = true,
                    saved = saved,
                )
            )
            send(DroplineProtocol.fileComplete(transferId, true, saved))
            val summary = if (files.size == 1) files[0].relPath else "${files.size} files"
            host.emitActivity(peerName, ActivityKind.FILE_RECEIVED, summary, formatBytes(totalBytes), saved)
            host.callbacks.onFileReceived(peerName, summary, saved)
        }

        /**
         * Receives an offer whose files carry no hashes: the sender hashes each file while it sends
         * it and reports the digests afterwards. Nothing is kept unless every digest matches, so a
         * file is written (and hashed) exactly once on both sides.
         */
        private fun receiveStreamedHashes(
            transferId: String,
            files: List<FileMeta>,
            progress: TransferProgress,
            customTreeUri: String?,
            cancelled: java.util.concurrent.atomic.AtomicBoolean,
        ): List<String> {
            val receiveId = host.nextId.getAndIncrement()
            val handles = mutableListOf<ReceivedFileHandle>()
            val digests = mutableListOf<String>()
            var bytesDone = 0L
            var currentFile = ""
            var filesDone = 0
            var failure: String? = null
            try {
                for ((idx, meta) in files.withIndex()) {
                    val safeRel = requireNotNull(sanitizeRelPath(meta.relPath)) { "unsafe path" }
                    currentFile = safeRel
                    val handle = host.callbacks.createReceivedFile(receiveId, idx, safeRel, customTreeUri)
                    handles.add(handle)
                    var received = bytesDone
                    var lastEmit = 0L
                    val digest = handle.output.use { out ->
                        DroplineProtocol.recvStreamComputingHash(sock.inputStream, meta.size, safeRel, out) { chunk ->
                            check(!cancelled.get())
                            received += chunk
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 80 || received == progress.bytesTotal) {
                                host.publishTransfer(
                                    progress.copy(
                                        currentFile = safeRel,
                                        filesDone = idx,
                                        bytesDone = received,
                                        fileBytesDone = received - bytesDone,
                                        fileBytesTotal = meta.size,
                                    )
                                )
                                lastEmit = now
                            }
                        }
                    }
                    digests.add(digest)
                    bytesDone += meta.size
                    filesDone++
                }
                failure = digestFailure(
                    DroplineProtocol.readEnvelope(sock.inputStream, DroplineConstants.MAX_TRUSTED_ENVELOPE_BYTES),
                    transferId,
                    files,
                    digests,
                )
                check(!cancelled.get())
                if (failure == null) {
                    for (handle in handles) handle.commit()
                }
            } catch (e: Exception) {
                failure = if (cancelled.get()) "Transfer cancelled" else (e.message ?: "receive error")
            }
            failure?.let { reason ->
                for (handle in handles) runCatching { handle.abort() }
                host.publishTransfer(
                    progress.copy(
                        currentFile = currentFile,
                        filesDone = filesDone,
                        bytesDone = bytesDone,
                        finished = true,
                        error = reason,
                    )
                )
                throw ReceiveFailedException(reason)
            }
            return handles.map { it.location }
        }

        /** Returns why the sender's digests do not match what arrived, or `null` when they all do. */
        private fun digestFailure(
            msg: JSONObject,
            transferId: String,
            files: List<FileMeta>,
            digests: List<String>,
        ): String? {
            if (msg.optString("type") != "file_digests") return "expected file_digests"
            if (msg.optString("transfer_id") != transferId) return "transfer id mismatch"
            val hashes = msg.optJSONArray("hashes") ?: return "missing file digests"
            if (hashes.length() != files.size || hashes.length() != digests.size) return "wrong number of digests"
            for (i in digests.indices) {
                val claimed = hashes.optString(i)
                if (claimed.length != SHA256_HEX_CHARS || !claimed.equals(digests[i], ignoreCase = true)) {
                    return "SHA-256 mismatch for ${files[i].relPath}"
                }
            }
            return null
        }

        private fun receiveFiles(
            files: List<FileMeta>,
            progress: TransferProgress,
            customTreeUri: String?,
            cancelled: java.util.concurrent.atomic.AtomicBoolean,
        ): List<String> {
            val receiveId = host.nextId.getAndIncrement()
            val saved = mutableListOf<String>()
            var bytesDone = 0L
            for ((idx, meta) in files.withIndex()) {
                var handle: ReceivedFileHandle? = null
                var received = bytesDone
                var lastEmit = 0L
                try {
                    val safeRel = requireNotNull(sanitizeRelPath(meta.relPath)) { "unsafe path" }
                    handle = host.callbacks.createReceivedFile(receiveId, idx, safeRel, customTreeUri)
                    handle.output.use { out ->
                        DroplineProtocol.recvStream(sock.inputStream, meta, out) { chunk ->
                            check(!cancelled.get())
                            received += chunk
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 80 || received == progress.bytesTotal) {
                                host.publishTransfer(
                                    progress.copy(
                                        currentFile = safeRel,
                                        filesDone = idx,
                                        bytesDone = received,
                                        fileBytesDone = received - bytesDone,
                                        fileBytesTotal = meta.size,
                                    )
                                )
                                lastEmit = now
                            }
                        }
                    }
                    check(!cancelled.get())
                    handle.commit()
                    saved.add(handle.location)
                    bytesDone += meta.size
                } catch (e: Exception) {
                    handle?.abort()
                    val reason = if (cancelled.get()) "Transfer cancelled" else (e.message ?: "receive error")
                    host.publishTransfer(
                        progress.copy(
                            currentFile = meta.relPath,
                            filesDone = idx,
                            bytesDone = bytesDone,
                            finished = true,
                            error = reason,
                        )
                    )
                    throw ReceiveFailedException(reason)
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
                host.callbacks.onClipboardText(peer.name, text)
                val preview = previewLine(text, 64)
                host.emitActivity(
                    peer.name,
                    ActivityKind.CLIPBOARD_RECEIVED,
                    preview,
                    "synced",
                    fullText = text.take(131_072),
                )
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
            host.callbacks.onOpenUrl(peer.name, clean)
            host.emitActivity(peer.name, ActivityKind.URL_RECEIVED, clean, "link", fullText = clean.take(131_072))
            ack(true)
        }

        private fun onNotePush(msg: JSONObject) {
            val peer = trustedOrRefuse() ?: return
            val clean = msg.optString("text").trim()
            host.callbacks.onNote(peer.name, clean)
            host.emitActivity(peer.name, ActivityKind.NOTE_RECEIVED, clean, "note", fullText = clean.take(131_072))
            ack(true)
        }
    }

    private fun pairResponse(accepted: Boolean, reason: String?): JSONObject = host.advertisedIps().let { ips ->
        DroplineProtocol.pairResponse(
            accepted = accepted,
            name = host.config.value.deviceName,
            os = OsKind.ANDROID,
            port = host.listeningPort,
            lanIp = ips.lanIp,
            tailscaleIp = ips.tailscaleIp,
            magicDns = null,
            reason = reason,
        )
    }

    private companion object {
        const val APPROVAL_POLL_MS = 150
        const val CANCEL_GRACE_MS = 1_000L
        const val DISCARD_TIMEOUT_MS = 5_000
        const val SHA256_HEX_CHARS = 64
    }
}
