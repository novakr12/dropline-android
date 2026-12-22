package io.github.novakr12.dropline.core

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.Locale

class DeviceIdentity(
    val cert: X509Certificate,
    val keyStore: KeyStore,
    val password: CharArray,
) {
    val fingerprint: String = sha256Hex(cert.encoded)
    val deviceId: String = fingerprint.take(16)

    companion object {
        private const val ALIAS = "dropline"
        private const val STORE_FILE = "identity.p12"
        private val STORE_PASSWORD = "dropline-local-identity".toCharArray()

        fun loadOrCreate(storageDir: File): DeviceIdentity {
            storageDir.mkdirs()
            val file = File(storageDir, STORE_FILE)
            if (file.exists()) {
                try {
                    val ks = KeyStore.getInstance("PKCS12")
                    file.inputStream().use { ks.load(it, STORE_PASSWORD) }
                    val cert = ks.getCertificate(ALIAS) as? X509Certificate
                    if (cert != null && ks.isKeyEntry(ALIAS)) {
                        return DeviceIdentity(cert, ks, STORE_PASSWORD)
                    }
                } catch (_: Exception) {
                    // Regenerate corrupted identity file below.
                }
            }

            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
            val keyPair = kpg.generateKeyPair()

            val now = System.currentTimeMillis()
            val notBefore = Date(now - 86_400_000L)
            val notAfter = Date(now + 20L * 365L * 86_400_000L)
            val serial = BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE)
            val subject = X500Name("CN=dropline.local")

            val builder = JcaX509v3CertificateBuilder(
                subject,
                serial,
                notBefore,
                notAfter,
                subject,
                keyPair.public,
            )
            val san = GeneralNames(
                arrayOf(
                    GeneralName(GeneralName.dNSName, "dropline.local"),
                    GeneralName(GeneralName.dNSName, "localhost"),
                )
            )
            builder.addExtension(Extension.subjectAlternativeName, false, san)

            val signer = JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private)
            val holder = builder.build(signer)
            val cert = JcaX509CertificateConverter().getCertificate(holder)

            val ks = KeyStore.getInstance("PKCS12")
            ks.load(null, STORE_PASSWORD)
            ks.setKeyEntry(ALIAS, keyPair.private, STORE_PASSWORD, arrayOf(cert))

            val baos = ByteArrayOutputStream()
            ks.store(baos, STORE_PASSWORD)
            atomicWrite(file, baos.toByteArray())

            return DeviceIdentity(cert, ks, STORE_PASSWORD)
        }

        fun randomNonce(): String = bytesToHex(ByteArray(32).also { SecureRandom().nextBytes(it) })

        fun pairCommitment(initiatorFp: String, responderFp: String, initiatorNonce: String): String =
            sha256Hex(
                "dropline-pair-commit-v2:$initiatorFp:$responderFp:$initiatorNonce"
                    .toByteArray(StandardCharsets.UTF_8),
            )

        /** 6-digit Short Authentication String both users compare while pairing. Matches the Rust core. */
        fun sasCode(
            initiatorFp: String,
            responderFp: String,
            initiatorNonce: String,
            responderNonce: String,
        ): String {
            val digest = sha256Hex(
                "dropline-sas-v2:$initiatorFp:$responderFp:$initiatorNonce:$responderNonce"
                    .toByteArray(StandardCharsets.UTF_8),
            )
            val code = digest.take(8).toLong(16) % 1_000_000L
            return String.format(Locale.US, "%03d %03d", code / 1000L, code % 1000L)
        }
    }
}

data class PairingInfo(
    val name: String,
    val fingerprint: String,
    val port: Int,
    val lanIp: String?,
    val tailscaleIp: String?,
    val magicDns: String?,
) {
    fun toUri(): String {
        val params = mutableListOf(
            "v=1",
            "name=${encodeParam(name)}",
            "fp=${fingerprint.lowercase(Locale.ROOT)}",
            "port=$port",
        )
        if (!lanIp.isNullOrBlank()) params.add("lan=${encodeParam(lanIp)}")
        if (!tailscaleIp.isNullOrBlank()) params.add("ts=${encodeParam(tailscaleIp)}")
        if (!magicDns.isNullOrBlank()) params.add("dns=${encodeParam(magicDns)}")
        return "dropline://pair?${params.joinToString("&")}"
    }

    fun endpoints(): List<PeerEndpoint> {
        val eps = mutableListOf<PeerEndpoint>()
        if (!lanIp.isNullOrBlank()) eps.add(PeerEndpoint(lanIp, port, LinkKind.LAN))
        if (!tailscaleIp.isNullOrBlank()) eps.add(PeerEndpoint(tailscaleIp, port, LinkKind.TAILSCALE))
        if (!magicDns.isNullOrBlank()) eps.add(PeerEndpoint(magicDns, port, LinkKind.TAILSCALE))
        return eps
    }

    companion object {
        private const val PREFIX = "dropline://pair?"

        fun fromUri(uri: String): PairingInfo {
            val trimmed = uri.trim()
            require(trimmed.startsWith(PREFIX)) { "URI must start with $PREFIX" }
            val query = trimmed.removePrefix(PREFIX)

            var name: String? = null
            var fp: String? = null
            var port = DroplineConstants.DEFAULT_PORT
            var lanIp: String? = null
            var tsIp: String? = null
            var magicDns: String? = null

            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                require(eq > 0) { "Invalid query parameter: $pair" }
                val k = pair.substring(0, eq)
                val v = decodeParam(pair.substring(eq + 1))
                when (k) {
                    "name" -> name = v
                    "fp" -> fp = v.lowercase(Locale.ROOT)
                    "port" -> port = v.toIntOrNull()?.takeIf { it in 1..65535 }
                        ?: throw IllegalArgumentException("Invalid port: $v")
                    "lan" -> if (v.isNotEmpty()) lanIp = v
                    "ts" -> if (v.isNotEmpty()) tsIp = v
                    "dns" -> if (v.isNotEmpty()) magicDns = v
                }
            }

            val fingerprint = fp ?: throw IllegalArgumentException("Pairing URI missing fp")
            require(fingerprint.length == 64 && fingerprint.all { it in '0'..'9' || it in 'a'..'f' }) {
                "Pairing URI has invalid SHA-256 fingerprint"
            }
            require(lanIp != null || tsIp != null || magicDns != null) {
                "Pairing URI has no reachable host endpoint"
            }

            return PairingInfo(
                name = name ?: "Dropline Device",
                fingerprint = fingerprint,
                port = port,
                lanIp = lanIp,
                tailscaleIp = tsIp,
                magicDns = magicDns,
            )
        }

        private fun encodeParam(value: String): String {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name())
                .replace("+", "%20")
                .replace("%7E", "~")
        }

        private fun decodeParam(value: String): String {
            return URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        }
    }
}
