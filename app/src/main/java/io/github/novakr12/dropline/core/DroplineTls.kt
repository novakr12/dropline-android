package io.github.novakr12.dropline.core

import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object DroplineTls {
    /** The only protocols we ever negotiate, newest first. */
    private val MODERN_PROTOCOLS = listOf("TLSv1.3", "TLSv1.2")

    // Accept self-signed certs during the handshake; callers verify the peer's SHA-256 fingerprint right after.
    private val acceptSelfSigned = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            if (chain.isEmpty()) throw IllegalArgumentException("Empty client certificate chain")
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            if (chain.isEmpty()) throw IllegalArgumentException("Empty server certificate chain")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    fun createSslContext(identity: DeviceIdentity): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(identity.keyStore, identity.password)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, arrayOf<TrustManager>(acceptSelfSigned), SecureRandom())
        return ctx
    }

    /**
     * Keeps only the modern protocols of [supported], TLS 1.3 ahead of TLS 1.2, so neither side can
     * downgrade a connection to the retired TLS 1.0/1.1 suites.
     */
    fun restrictTlsProtocols(supported: Array<String>): Array<String> =
        MODERN_PROTOCOLS.filter { it in supported }.toTypedArray()

    private fun applyModernProtocols(server: SSLServerSocket) {
        val modern = restrictTlsProtocols(server.supportedProtocols)
        if (modern.isNotEmpty()) server.enabledProtocols = modern
    }

    private fun applyModernProtocols(socket: SSLSocket) {
        val modern = restrictTlsProtocols(socket.supportedProtocols)
        if (modern.isNotEmpty()) socket.enabledProtocols = modern
    }

    fun createServerSocket(sslContext: SSLContext, bindHost: String, port: Int): SSLServerSocket {
        val server = sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket
        applyModernProtocols(server)
        server.reuseAddress = true
        server.needClientAuth = true
        server.bind(InetSocketAddress(bindHost, port))
        return server
    }

    fun peerFingerprint(socket: SSLSocket): String {
        val certs = socket.session.peerCertificates
        val first = certs.firstOrNull() as? X509Certificate
            ?: throw IllegalStateException("Peer did not present an X.509 certificate")
        return sha256Hex(first.encoded)
    }

    fun connectToEndpoints(
        endpoints: List<PeerEndpoint>,
        sslContext: SSLContext,
        expectedFp: String? = null,
        onSocket: (Socket) -> Unit = {},
    ): Triple<SSLSocket, LinkKind, String> {
        require(endpoints.isNotEmpty()) { "No reachable endpoints for peer" }
        val sorted = endpoints.sortedBy { it.kind.priority }
        var lastError: Exception? = null

        for ((idx, ep) in sorted.withIndex()) {
            // Use a short LAN timeout whenever another endpoint remains as a fallback so stale LAN IPs fail fast.
            val hasLaterFallback = idx < sorted.lastIndex
            val timeoutMs = if (ep.kind == LinkKind.LAN && hasLaterFallback) 400 else 3000
            val raw = Socket()
            onSocket(raw)
            try {
                raw.tcpNoDelay = true
                raw.connect(InetSocketAddress(ep.host, ep.port), timeoutMs)
                val socket = sslContext.socketFactory.createSocket(raw, ep.host, ep.port, true) as SSLSocket
                applyModernProtocols(socket)
                val params = socket.sslParameters
                params.serverNames = listOf(SNIHostName("dropline.local"))
                socket.sslParameters = params
                socket.soTimeout = 10_000
                socket.startHandshake()
                socket.soTimeout = 30_000
                val fp = peerFingerprint(socket)
                check(expectedFp == null || fp.equals(expectedFp, ignoreCase = true)) { "Peer fingerprint mismatch" }
                return Triple(socket, ep.kind, fp)
            } catch (e: Exception) {
                lastError = e
                try {
                    raw.close()
                } catch (_: Exception) {
                }
            }
        }
        throw IllegalStateException(lastError?.message ?: "Connection failed", lastError)
    }
}
