package io.github.novakr12.dropline.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLSocket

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
                        DroplineProtocol.readEnvelope(it.inputStream)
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
                    host.saveTrustedPeer(trusted)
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
        val (peerName, _) = host.resolveEndpoints(peerFp)
        val transferId = "${java.lang.Long.toHexString(System.currentTimeMillis())}-${host.nextId.getAndIncrement()}"
        val guard = SocketGuard(host.stallTimeoutMs, stop)
        try {
            guard.run { sendFilesInner(peerFp, files, transferId, peerName, backup, batch, guard, report) }
        } catch (e: StoppedException) {
            host.updateTransfer { shown -> shown?.takeIf { it.transferId != transferId } }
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
                        else -> host.confirmTimeoutMs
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
            host.emitActivity(peerName, ActivityKind.FILE_SENT, summary, "${formatBytes(totalBytes)} via ${link.label}")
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

    private companion object {
        const val BACKUP_CONFIRM_TIMEOUT_MS = 10 * 60_000L
        const val FAILURE_REASON_TIMEOUT_MS = 2_000L
    }
}
