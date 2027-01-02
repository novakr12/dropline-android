package io.github.novakr12.dropline.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** A file that can never be sent as offered, unlike a connection problem that a retry may fix. */
class UnsendableFileException(
    message: String,
    val retryWithoutSize: Boolean = false,
) : IllegalStateException(message)

/** The other device said no or gave up, unlike a connection problem that a retry may fix. */
class PeerRefusedException(message: String) : IllegalStateException(message)

object DroplineProtocol {
    private const val MAX_JSON_DEPTH = 32

    fun writeEnvelope(out: OutputStream, env: JSONObject) {
        val payload = env.toString().toByteArray(StandardCharsets.UTF_8)
        require(payload.isNotEmpty() && payload.size <= DroplineConstants.MAX_TRUSTED_ENVELOPE_BYTES) {
            "Envelope size out of range: ${payload.size}"
        }
        val frame = ByteArray(4 + payload.size)
        val len = payload.size
        frame[0] = ((len ushr 24) and 0xff).toByte()
        frame[1] = ((len ushr 16) and 0xff).toByte()
        frame[2] = ((len ushr 8) and 0xff).toByte()
        frame[3] = (len and 0xff).toByte()
        System.arraycopy(payload, 0, frame, 4, len)
        out.write(frame)
        out.flush()
    }

    fun readEnvelope(input: InputStream, maxBytes: Int = DroplineConstants.MAX_ENVELOPE_BYTES): JSONObject {
        val dis = DataInputStream(input)
        val len = dis.readInt()
        require(len in 1..maxBytes) {
            "Invalid envelope length: $len"
        }
        val buf = ByteArray(len)
        dis.readFully(buf)
        val json = String(buf, StandardCharsets.UTF_8)
        requireShallow(json)
        return JSONObject(json)
    }

    /**
     * Android's JSON parser recurses per nesting level, so a deep message would overflow the stack.
     * It also accepts comments, single quotes and bare words, which could hide brackets from this
     * scan. No Dropline peer writes those, so they are refused.
     */
    private fun requireShallow(json: String) {
        var depth = 0
        var inString = false
        var i = 0
        while (i < json.length) {
            when (json[i]) {
                '\\' -> if (inString) i++
                '"' -> {
                    require(inString || i == 0 || json[i - 1] in " \t\r\n{[,:") { "Invalid envelope" }
                    inString = !inString
                }
                '{', '[' -> if (!inString) require(++depth <= MAX_JSON_DEPTH) { "Envelope nested too deeply" }
                '}', ']' -> if (!inString) require(--depth >= 0) { "Invalid envelope" }
                '\'', '#', '/' -> require(inString) { "Invalid envelope" }
            }
            i++
        }
    }

    fun hello(
        deviceId: String,
        name: String,
        os: OsKind,
        port: Int,
        lanIp: String?,
        tailscaleIp: String?,
        magicDns: String?,
    ): JSONObject = JSONObject().apply {
        put("type", "hello")
        put("version", DroplineConstants.PROTOCOL_VERSION)
        put("device_id", deviceId)
        put("name", name)
        put("os", os.wire)
        put("port", port)
        put("lan_ip", lanIp ?: JSONObject.NULL)
        put("tailscale_ip", tailscaleIp ?: JSONObject.NULL)
        put("magic_dns", magicDns ?: JSONObject.NULL)
    }

    fun pairRequest(
        name: String,
        os: OsKind,
        port: Int,
        lanIp: String?,
        tailscaleIp: String?,
        magicDns: String?,
        commitment: String,
    ): JSONObject = JSONObject().apply {
        put("type", "pair_request")
        put("commitment", commitment)
        put("name", name)
        put("os", os.wire)
        put("port", port)
        put("lan_ip", lanIp ?: JSONObject.NULL)
        put("tailscale_ip", tailscaleIp ?: JSONObject.NULL)
        put("magic_dns", magicDns ?: JSONObject.NULL)
    }

    fun pairNonce(nonce: String): JSONObject = JSONObject().apply {
        put("type", "pair_nonce")
        put("nonce", nonce)
    }

    fun pairResponse(
        accepted: Boolean,
        name: String,
        os: OsKind,
        port: Int,
        lanIp: String?,
        tailscaleIp: String?,
        magicDns: String?,
        reason: String? = null,
    ): JSONObject = JSONObject().apply {
        put("type", "pair_response")
        put("accepted", accepted)
        put("name", name)
        put("os", os.wire)
        put("port", port)
        put("lan_ip", lanIp ?: JSONObject.NULL)
        put("tailscale_ip", tailscaleIp ?: JSONObject.NULL)
        put("magic_dns", magicDns ?: JSONObject.NULL)
        put("reason", reason ?: JSONObject.NULL)
    }

    fun fileOffer(
        transferId: String,
        files: List<FileMeta>,
        totalBytes: Long,
        backup: Boolean = false,
        batch: Batch? = null,
        streamedHashes: Boolean = false,
    ): JSONObject = JSONObject().apply {
        put("type", "file_offer")
        if (backup) put("backup", true)
        if (batch != null) {
            put("batch", JSONObject().put("number", batch.number).put("total", batch.total))
        }
        put("transfer_id", transferId)
        put("total_bytes", totalBytes)
        // Only streamed offers carry the flag; pre-hashed offers stay byte-identical to Rust.
        if (streamedHashes) put("streamed_hashes", true)
        val arr = JSONArray()
        for (f in files) {
            arr.put(
                JSONObject().apply {
                    put("rel_path", f.relPath)
                    put("size", f.size)
                    put("sha256", f.sha256)
                }
            )
        }
        put("files", arr)
    }

    fun fileAccept(
        transferId: String,
        accepted: Boolean,
        reason: String? = null,
        streamedHashes: Boolean = false,
    ): JSONObject = JSONObject().apply {
        put("type", "file_accept")
        put("transfer_id", transferId)
        put("accepted", accepted)
        put("reason", reason ?: JSONObject.NULL)
        // Accepting in streamed mode tells the sender to hash while it sends.
        if (streamedHashes) put("streamed_hashes", true)
    }

    /** The per-file SHA-256 values a sender hashes on the fly, sent after all the bytes. */
    fun fileDigests(transferId: String, hashes: List<String>): JSONObject = JSONObject().apply {
        put("type", "file_digests")
        put("transfer_id", transferId)
        put("hashes", JSONArray(hashes))
    }

    fun fileComplete(
        transferId: String,
        ok: Boolean,
        savedPaths: List<String>,
        reason: String? = null,
    ): JSONObject = JSONObject().apply {
        put("type", "file_complete")
        put("transfer_id", transferId)
        put("ok", ok)
        put("saved_paths", JSONArray(savedPaths))
        put("reason", reason ?: JSONObject.NULL)
    }

    fun clipboardPush(
        kind: String,
        size: Long,
        sha256: String,
    ): JSONObject = JSONObject().apply {
        put("type", "clipboard_push")
        put("kind", kind)
        put("size", size)
        put("sha256", sha256)
    }

    fun openUrl(url: String): JSONObject = JSONObject().apply {
        put("type", "open_url")
        put("url", url)
    }

    fun notePush(text: String): JSONObject = JSONObject().apply {
        put("type", "note_push")
        put("text", text)
    }

    fun ack(ok: Boolean, reason: String? = null): JSONObject = JSONObject().apply {
        put("type", "ack")
        put("ok", ok)
        put("reason", reason ?: JSONObject.NULL)
    }

    fun optNonEmpty(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key).takeIf { it.isNotEmpty() }
    }

    fun parseFileList(arr: JSONArray): List<FileMeta> {
        val out = mutableListOf<FileMeta>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                FileMeta(
                    relPath = o.getString("rel_path"),
                    size = o.getLong("size"),
                    sha256 = o.getString("sha256"),
                )
            )
        }
        return out
    }

    fun hashStream(input: InputStream, onChunk: () -> Unit = {}): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(DroplineConstants.CHUNK_SIZE)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            onChunk()
            if (n <= 0) break
            digest.update(buf, 0, n)
            total += n
        }
        return total to bytesToHex(digest.digest())
    }

    fun sendStream(
        out: OutputStream,
        input: InputStream,
        expectedSize: Long,
        onChunk: (Long) -> Unit,
    ) {
        val buf = ByteArray(DroplineConstants.CHUNK_SIZE)
        var sent = 0L
        while (sent < expectedSize) {
            val n = input.read(buf, 0, minOf(expectedSize - sent, buf.size.toLong()).toInt())
            if (n <= 0) break
            out.write(buf, 0, n)
            sent += n
            onChunk(n.toLong())
        }
        out.flush()
        if (sent != expectedSize) {
            throw UnsendableFileException(
                "File size changed while sending: expected $expectedSize, sent $sent",
                retryWithoutSize = true,
            )
        }
        if (input.read(buf, 0, 1) > 0) {
            throw UnsendableFileException(
                "File size changed while sending: stream exceeds expected $expectedSize bytes",
                retryWithoutSize = true,
            )
        }
    }

    fun recvStream(
        input: InputStream,
        meta: FileMeta,
        dest: OutputStream,
        onChunk: (Long) -> Unit,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(DroplineConstants.CHUNK_SIZE)
        var remaining = meta.size
        while (remaining > 0) {
            val want = minOf(remaining, buf.size.toLong()).toInt()
            val n = input.read(buf, 0, want)
            if (n < 0) throw EOFException("Unexpected EOF while receiving ${meta.relPath}")
            dest.write(buf, 0, n)
            digest.update(buf, 0, n)
            remaining -= n
            onChunk(n.toLong())
        }
        dest.flush()
        val got = bytesToHex(digest.digest())
        if (!got.equals(meta.sha256, ignoreCase = true)) {
            throw IllegalStateException("SHA-256 mismatch for ${meta.relPath}: expected ${meta.sha256}, got $got")
        }
    }

    /** Streams [expectedSize] bytes while hashing them: the file is read only once. */
    fun sendStreamHashing(
        out: OutputStream,
        input: InputStream,
        expectedSize: Long,
        onChunk: (Long) -> Unit,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(DroplineConstants.CHUNK_SIZE)
        var sent = 0L
        while (sent < expectedSize) {
            val n = input.read(buf, 0, minOf(expectedSize - sent, buf.size.toLong()).toInt())
            if (n <= 0) break
            out.write(buf, 0, n)
            digest.update(buf, 0, n)
            sent += n
            onChunk(n.toLong())
        }
        out.flush()
        if (sent != expectedSize) {
            throw UnsendableFileException(
                "File size changed while sending: expected $expectedSize, sent $sent",
                retryWithoutSize = true,
            )
        }
        if (input.read(buf, 0, 1) > 0) {
            throw UnsendableFileException(
                "File size changed while sending: stream exceeds expected $expectedSize bytes",
                retryWithoutSize = true,
            )
        }
        return bytesToHex(digest.digest())
    }

    /**
     * Receives [expectedSize] bytes into [dest] and returns their lowercase hex SHA-256. Unlike
     * [recvStream] nothing is verified yet: the sender reports its digests in a `file_digests`
     * envelope once every byte has arrived.
     */
    fun recvStreamComputingHash(
        input: InputStream,
        expectedSize: Long,
        relPath: String,
        dest: OutputStream,
        onChunk: (Long) -> Unit,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(DroplineConstants.CHUNK_SIZE)
        var remaining = expectedSize
        while (remaining > 0) {
            val want = minOf(remaining, buf.size.toLong()).toInt()
            val n = input.read(buf, 0, want)
            if (n < 0) throw EOFException("Unexpected EOF while receiving $relPath")
            dest.write(buf, 0, n)
            digest.update(buf, 0, n)
            remaining -= n
            onChunk(n.toLong())
        }
        dest.flush()
        return bytesToHex(digest.digest())
    }

    fun readExact(input: InputStream, size: Int): ByteArray {
        val out = ByteArray(size)
        DataInputStream(input).readFully(out)
        return out
    }
}
