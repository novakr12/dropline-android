package io.github.novakr12.dropline

import io.github.novakr12.dropline.core.Batch
import io.github.novakr12.dropline.core.DeviceIdentity
import io.github.novakr12.dropline.core.DroplineProtocol
import io.github.novakr12.dropline.core.FileMeta
import io.github.novakr12.dropline.core.OsKind
import io.github.novakr12.dropline.core.PairingInfo
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * Golden wire vectors shared verbatim with the Rust `dropline-core` crate.
 *
 * These are plain local JUnit tests: they need neither the desktop binary (`DROPLINE_BIN`) nor any
 * environment variable, so they run always-on. If a vector here ever disagrees with the Rust
 * test-suite, the two implementations have drifted and the wire format is no longer compatible.
 */
class ProtocolVectorsTest {

    private companion object {
        const val INIT_FP = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val RESP_FP = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
        val INIT_NONCE = "aa".repeat(32)
        val RESP_NONCE = "55".repeat(32)

        const val COMMITMENT = "144c3dc7815c306196b8f84ca6d7f7e109d93c40b7cab185537c4b6afab243e9"
        const val SAS = "838 117"

        const val PAIR_URI =
            "dropline://pair?v=1&name=Fedora%20Workstation&fp=" +
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" +
                "&port=42420&lan=192.168.1.42&ts=100.64.0.9&dns=laptop.tailnet.ts.net"

        const val RUST_PAREN_URI =
            "dropline://pair?v=1&name=My%20Laptop%20%28Linux%29&fp=" +
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" +
                "&port=42420&lan=192.168.1.42&ts=100.64.0.9&dns=laptop.tailnet.ts.net"

        const val SHA_ABCDEF = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val SHA_EMPTY = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val SHA_AAA = "a".repeat(64)

        const val GOLDEN_HELLO = """{"type":"hello","version":1,"device_id":"0123456789abcdef","name":"Fedora Workstation","os":"linux","port":42420,"lan_ip":"192.168.1.42","tailscale_ip":"100.64.0.9","magic_dns":"laptop.tailnet.ts.net"}"""

        const val GOLDEN_PAIR_REQUEST = """{"type":"pair_request","name":"Pixel 9","os":"android","port":42420,"lan_ip":"192.168.1.77","tailscale_ip":null,"magic_dns":null,"commitment":"144c3dc7815c306196b8f84ca6d7f7e109d93c40b7cab185537c4b6afab243e9"}"""

        const val GOLDEN_PAIR_NONCE = """{"type":"pair_nonce","nonce":"5555555555555555555555555555555555555555555555555555555555555555"}"""

        const val GOLDEN_PAIR_RESPONSE = """{"type":"pair_response","accepted":true,"name":"Fedora Workstation","os":"linux","port":42420,"lan_ip":"192.168.1.42","tailscale_ip":null,"magic_dns":null,"reason":null}"""

        const val GOLDEN_FILE_OFFER = """{"type":"file_offer","transfer_id":"tx-001","files":[{"rel_path":"docs/readme.txt","size":12,"sha256":"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"}],"total_bytes":12}"""

        const val GOLDEN_FILE_OFFER_BACKUP = """{"type":"file_offer","transfer_id":"tx-002","files":[{"rel_path":"DCIM/Camera/IMG_001.jpg","size":4096,"sha256":"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"}],"total_bytes":4096,"backup":true,"batch":{"number":2,"total":5}}"""

        const val GOLDEN_FILE_ACCEPT = """{"type":"file_accept","transfer_id":"tx-001","accepted":true,"reason":null}"""

        const val GOLDEN_FILE_OFFER_STREAMED = """{"type":"file_offer","transfer_id":"tx-003","files":[{"rel_path":"docs/readme.txt","size":12,"sha256":""}],"total_bytes":12,"streamed_hashes":true}"""

        const val GOLDEN_FILE_ACCEPT_STREAMED = """{"type":"file_accept","transfer_id":"tx-001","accepted":true,"reason":null,"streamed_hashes":true}"""

        const val SHA256_HELLO = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"

        const val GOLDEN_FILE_DIGESTS = """{"type":"file_digests","transfer_id":"tx-001","hashes":["2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"]}"""

        const val GOLDEN_FILE_COMPLETE = """{"type":"file_complete","transfer_id":"tx-001","ok":true,"saved_paths":["/downloads/readme.txt"],"reason":null}"""

        const val GOLDEN_CLIPBOARD_TEXT = """{"type":"clipboard_push","kind":"text","size":5,"sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"""

        const val GOLDEN_CLIPBOARD_IMAGE = """{"type":"clipboard_push","kind":"image_png","size":4096,"sha256":"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"}"""

        const val GOLDEN_OPEN_URL = """{"type":"open_url","url":"https://example.com/test?a=1&b=2"}"""

        const val GOLDEN_NOTE_PUSH = """{"type":"note_push","text":"hello from dropline"}"""

        const val GOLDEN_ACK = """{"type":"ack","ok":true,"reason":null}"""

        const val GOLDEN_FILES_ARRAY = """[{"rel_path":"docs/readme.txt","size":12,"sha256":"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"},{"rel_path":"DCIM/Camera/IMG_001.jpg","size":4096,"sha256":"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"}]"""
    }

    // ---------------------------------------------------------------- 1. crypto

    @Test
    fun pairCommitmentMatchesRustGoldenVector() {
        assertEquals(COMMITMENT, DeviceIdentity.pairCommitment(INIT_FP, RESP_FP, INIT_NONCE))
    }

    @Test
    fun sasCodeMatchesRustGoldenVector() {
        val sas = DeviceIdentity.sasCode(INIT_FP, RESP_FP, INIT_NONCE, RESP_NONCE)
        assertEquals(SAS, sas)
        assertTrue(sas.matches(Regex("\\d{3} \\d{3}")))
    }

    // ------------------------------------------------------------ 2. pairing URI

    @Test
    fun pairingUriMatchesRustGoldenVector() {
        val info = PairingInfo(
            name = "Fedora Workstation",
            fingerprint = INIT_FP,
            port = 42420,
            lanIp = "192.168.1.42",
            tailscaleIp = "100.64.0.9",
            magicDns = "laptop.tailnet.ts.net",
        )
        val uri = info.toUri()
        assertEquals(PAIR_URI, uri)
        assertEquals(info, PairingInfo.fromUri(PAIR_URI))
    }

    @Test
    fun pairingUriParsesRustPercentEncodedParentheses() {
        val parsed = PairingInfo.fromUri(RUST_PAREN_URI)
        assertEquals("My Laptop (Linux)", parsed.name)
        assertEquals(INIT_FP, parsed.fingerprint)
        assertEquals(42420, parsed.port)
        assertEquals("192.168.1.42", parsed.lanIp)
        assertEquals("100.64.0.9", parsed.tailscaleIp)
        assertEquals("laptop.tailnet.ts.net", parsed.magicDns)
        // Encoding back must reproduce the Rust URI byte for byte.
        assertEquals(RUST_PAREN_URI, parsed.toUri())
    }

    // -------------------------------------------------------- 3. envelope JSON

    @Test
    fun helloEnvelopeMatchesRustGoldenJson() {
        assertGolden(
            GOLDEN_HELLO,
            DroplineProtocol.hello(
                deviceId = "0123456789abcdef",
                name = "Fedora Workstation",
                os = OsKind.LINUX,
                port = 42420,
                lanIp = "192.168.1.42",
                tailscaleIp = "100.64.0.9",
                magicDns = "laptop.tailnet.ts.net",
            ),
        )
    }

    @Test
    fun pairRequestEnvelopeMatchesRustGoldenJson() {
        assertGolden(
            GOLDEN_PAIR_REQUEST,
            DroplineProtocol.pairRequest(
                name = "Pixel 9",
                os = OsKind.ANDROID,
                port = 42420,
                lanIp = "192.168.1.77",
                tailscaleIp = null,
                magicDns = null,
                commitment = COMMITMENT,
            ),
        )
    }

    @Test
    fun pairNonceEnvelopeMatchesRustGoldenJson() {
        assertGolden(GOLDEN_PAIR_NONCE, DroplineProtocol.pairNonce(RESP_NONCE))
    }

    @Test
    fun pairResponseEnvelopeMatchesRustGoldenJson() {
        assertGolden(
            GOLDEN_PAIR_RESPONSE,
            DroplineProtocol.pairResponse(
                accepted = true,
                name = "Fedora Workstation",
                os = OsKind.LINUX,
                port = 42420,
                lanIp = "192.168.1.42",
                tailscaleIp = null,
                magicDns = null,
                reason = null,
            ),
        )
    }

    @Test
    fun fileOfferEnvelopeMatchesRustGoldenJson() {
        val offer = DroplineProtocol.fileOffer(
            transferId = "tx-001",
            files = listOf(FileMeta(relPath = "docs/readme.txt", size = 12L, sha256 = SHA_EMPTY)),
            totalBytes = 12L,
        )
        assertGolden(GOLDEN_FILE_OFFER, offer)
        // Regular offers must stay wire-identical to the Rust serializer: no backup/batch keys.
        assertFalse("regular file_offer must not carry backup", offer.has("backup"))
        assertFalse("regular file_offer must not carry batch", offer.has("batch"))
        assertFalse(GOLDEN_FILE_OFFER.contains("backup"))
        assertFalse(GOLDEN_FILE_OFFER.contains("batch"))
    }

    @Test
    fun fileOfferBackupAndBatchEnvelopeMatchesRustGoldenJson() {
        val offer = DroplineProtocol.fileOffer(
            transferId = "tx-002",
            files = listOf(FileMeta(relPath = "DCIM/Camera/IMG_001.jpg", size = 4096L, sha256 = SHA_ABCDEF)),
            totalBytes = 4096L,
            backup = true,
            batch = Batch(number = 2, total = 5),
        )
        assertGolden(GOLDEN_FILE_OFFER_BACKUP, offer)
        assertTrue(offer.getBoolean("backup"))
        assertEquals(2, offer.getJSONObject("batch").getInt("number"))
        assertEquals(5, offer.getJSONObject("batch").getInt("total"))
    }

    @Test
    fun fileAcceptEnvelopeMatchesRustGoldenJson() {
        assertGolden(GOLDEN_FILE_ACCEPT, DroplineProtocol.fileAccept("tx-001", accepted = true))
    }

    @Test
    fun streamedFileOfferEnvelopeMatchesRustGoldenJson() {
        val offer = DroplineProtocol.fileOffer(
            transferId = "tx-003",
            files = listOf(FileMeta(relPath = "docs/readme.txt", size = 12L, sha256 = "")),
            totalBytes = 12L,
            streamedHashes = true,
        )
        assertGolden(GOLDEN_FILE_OFFER_STREAMED, offer)
        assertTrue(offer.getBoolean("streamed_hashes"))
        // A streamed offer carries no digest: the sender reports it once the bytes are out.
        assertEquals("", offer.getJSONArray("files").getJSONObject(0).getString("sha256"))
    }

    @Test
    fun streamedFileAcceptEnvelopeMatchesRustGoldenJson() {
        val accept = DroplineProtocol.fileAccept("tx-001", accepted = true, streamedHashes = true)
        assertGolden(GOLDEN_FILE_ACCEPT_STREAMED, accept)
        assertTrue(accept.getBoolean("streamed_hashes"))
        // A plain accept stays wire-identical to Rust: no streamed_hashes key at all.
        assertFalse(DroplineProtocol.fileAccept("tx-001", accepted = true).has("streamed_hashes"))
    }

    @Test
    fun fileDigestsEnvelopeMatchesRustGoldenJson() {
        val digests = DroplineProtocol.fileDigests("tx-001", listOf(SHA256_HELLO))
        assertGolden(GOLDEN_FILE_DIGESTS, digests)
        assertEquals(SHA256_HELLO, digests.getJSONArray("hashes").getString(0))
    }

    @Test
    fun fileCompleteEnvelopeMatchesRustGoldenJson() {
        assertGolden(
            GOLDEN_FILE_COMPLETE,
            DroplineProtocol.fileComplete(
                transferId = "tx-001",
                ok = true,
                savedPaths = listOf("/downloads/readme.txt"),
                reason = null,
            ),
        )
    }

    @Test
    fun clipboardPushEnvelopesMatchRustGoldenJson() {
        assertGolden(
            GOLDEN_CLIPBOARD_TEXT,
            DroplineProtocol.clipboardPush(kind = "text", size = 5L, sha256 = SHA_AAA),
        )
        assertGolden(
            GOLDEN_CLIPBOARD_IMAGE,
            DroplineProtocol.clipboardPush(kind = "image_png", size = 4096L, sha256 = SHA_ABCDEF),
        )
    }

    @Test
    fun openUrlEnvelopeMatchesRustGoldenJson() {
        assertGolden(GOLDEN_OPEN_URL, DroplineProtocol.openUrl("https://example.com/test?a=1&b=2"))
    }

    @Test
    fun notePushEnvelopeMatchesRustGoldenJson() {
        assertGolden(GOLDEN_NOTE_PUSH, DroplineProtocol.notePush("hello from dropline"))
    }

    @Test
    fun ackEnvelopeMatchesRustGoldenJson() {
        assertGolden(GOLDEN_ACK, DroplineProtocol.ack(ok = true, reason = null))
    }

    @Test
    fun parseFileListMatchesRustGoldenFilesArray() {
        val expected = listOf(
            FileMeta(relPath = "docs/readme.txt", size = 12L, sha256 = SHA_EMPTY),
            FileMeta(relPath = "DCIM/Camera/IMG_001.jpg", size = 4096L, sha256 = SHA_ABCDEF),
        )
        assertEquals(expected, DroplineProtocol.parseFileList(JSONArray(GOLDEN_FILES_ARRAY)))

        // The same array extracted from the golden file_offer envelope parses identically.
        val offerFiles = JSONObject(GOLDEN_FILE_OFFER).getJSONArray("files")
        assertEquals(
            listOf(FileMeta(relPath = "docs/readme.txt", size = 12L, sha256 = SHA_EMPTY)),
            DroplineProtocol.parseFileList(offerFiles),
        )
    }

    // -------------------------------------------------------- 4. framing (4-byte BE)

    @Test
    fun framedEnvelopeUsesBigEndianLengthPrefixAndRoundTrips() {
        val envelopes = listOf(
            DroplineProtocol.notePush("hello from dropline"),
            DroplineProtocol.ack(ok = true),
            DroplineProtocol.notePush("Zdravo, škola 👋"),
            DroplineProtocol.hello(
                deviceId = "0123456789abcdef",
                name = "Fedora Workstation",
                os = OsKind.LINUX,
                port = 42420,
                lanIp = "192.168.1.42",
                tailscaleIp = "100.64.0.9",
                magicDns = "laptop.tailnet.ts.net",
            ),
        )

        for (envelope in envelopes) {
            val framed = frame(envelope)
            val payload = envelope.toString().toByteArray(StandardCharsets.UTF_8)

            assertEquals(payload.size + 4, framed.size)
            // 4-byte big-endian prefix == UTF-8 payload byte count.
            assertEquals(payload.size, ByteBuffer.wrap(framed, 0, 4).getInt(0))
            assertEquals((payload.size ushr 24) and 0xff, framed[0].toInt() and 0xff)
            assertEquals((payload.size ushr 16) and 0xff, framed[1].toInt() and 0xff)
            assertEquals((payload.size ushr 8) and 0xff, framed[2].toInt() and 0xff)
            assertEquals(payload.size and 0xff, framed[3].toInt() and 0xff)
            assertEquals(
                String(payload, StandardCharsets.UTF_8),
                String(framed, 4, payload.size, StandardCharsets.UTF_8),
            )

            val read = DroplineProtocol.readEnvelope(ByteArrayInputStream(framed))
            assertEquals(canonical(JSONObject(envelope.toString())), canonical(read))
        }
    }

    @Test
    fun lengthPrefixCountsUtf8BytesNotChars() {
        val envelope = DroplineProtocol.notePush("Zdravo, škola 👋")
        val text = envelope.toString()
        val utf8 = text.toByteArray(StandardCharsets.UTF_8)
        assertTrue(utf8.size > text.length)

        val framed = frame(envelope)
        assertEquals(utf8.size, ByteBuffer.wrap(framed, 0, 4).getInt(0))
        assertEquals(
            "Zdravo, škola 👋",
            DroplineProtocol.readEnvelope(ByteArrayInputStream(framed)).getString("text"),
        )
    }

    // ------------------------------------------------------------------ helpers

    private fun frame(envelope: JSONObject): ByteArray {
        val out = ByteArrayOutputStream()
        DroplineProtocol.writeEnvelope(out, envelope)
        return out.toByteArray()
    }

    private fun assertGolden(expectedJson: String, actual: JSONObject) {
        assertEquals(canonical(JSONObject(expectedJson)), canonical(actual))
    }

    /**
     * Order-independent, type-tolerant view of a JSON value. `org.json.JSONObject.toString()` does
     * not guarantee key order, so goldens are compared structurally: numbers collapse to `Long`,
     * `JSONObject.NULL` collapses to `null` and keys are sorted.
     */
    private fun canonical(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> value.keys().asSequence().toList().sorted()
            .associateWith { canonical(value.get(it)) }
        is JSONArray -> List(value.length()) { canonical(value.get(it)) }
        is Number -> value.toLong()
        else -> value
    }
}
