package io.github.novakr12.dropline.core

import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.Locale

object DroplineConstants {
    const val DEFAULT_PORT = 42420
    const val MDNS_SERVICE_TYPE = "_dropline._tcp."
    const val PROTOCOL_VERSION = 1
    const val MAX_ENVELOPE_BYTES = 64 * 1024

    const val MAX_TRUSTED_ENVELOPE_BYTES = 4 * 1024 * 1024
    const val CHUNK_SIZE = 256 * 1024
    const val MAX_CLIPBOARD_BYTES = 16 * 1024 * 1024
    const val MAX_STORED_CLIPBOARD_BYTES = 800 * 1024
}

const val CAMERA_FOLDER = "DCIM/Camera"

fun previewLine(text: String, max: Int): String = text.trimStart().lineSequence().first().trimEnd().take(max)

enum class OsKind(val wire: String, val label: String) {
    LINUX("linux", "Linux"),
    WINDOWS("windows", "Windows"),
    MACOS("macos", "macOS"),
    ANDROID("android", "Android"),
    UNKNOWN("unknown", "Device");

    companion object {
        fun parse(raw: String?): OsKind = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "linux" -> LINUX
            "windows" -> WINDOWS
            "macos", "darwin" -> MACOS
            "android" -> ANDROID
            else -> UNKNOWN
        }
    }
}

enum class LinkKind(val wire: String, val label: String, val priority: Int) {
    LAN("lan", "LAN", 0),
    DIRECT("direct", "Direct", 1),
    TAILSCALE("tailscale", "Tailscale", 2);

    companion object {
        fun parse(raw: String?): LinkKind = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "lan" -> LAN
            "tailscale" -> TAILSCALE
            else -> DIRECT
        }
    }
}

data class PeerEndpoint(
    val host: String,
    val port: Int,
    val kind: LinkKind,
)

data class TrustedPeer(
    val deviceId: String,
    val name: String,
    val os: OsKind,
    val fingerprint: String,
    val lanIp: String?,
    val directIp: String? = null,
    val tailscaleIp: String?,
    val magicDns: String?,
    val port: Int,
    val pairedAtMs: Long,
) {
    fun rememberAddress(ip: String?): TrustedPeer =
        if (ip.isNullOrBlank() || ip in listOf(lanIp, directIp, tailscaleIp)) this else copy(directIp = ip)

    fun endpoints(): List<PeerEndpoint> {
        val out = mutableListOf<PeerEndpoint>()
        if (!lanIp.isNullOrBlank()) {
            out.add(PeerEndpoint(lanIp, port, LinkKind.LAN))
        }
        if (!directIp.isNullOrBlank() && out.none { it.host == directIp }) {
            out.add(PeerEndpoint(directIp, port, LinkKind.DIRECT))
        }
        if (!tailscaleIp.isNullOrBlank() && out.none { it.host == tailscaleIp }) {
            out.add(PeerEndpoint(tailscaleIp, port, LinkKind.TAILSCALE))
        }
        if (!magicDns.isNullOrBlank() && out.none { it.host == magicDns }) {
            out.add(PeerEndpoint(magicDns, port, LinkKind.TAILSCALE))
        }
        return out
    }
}

data class DiscoveredPeer(
    val deviceId: String,
    val name: String,
    val os: OsKind,
    val fingerprint: String,
    val endpoints: List<PeerEndpoint>,
    val paired: Boolean,
    val online: Boolean,
    val lastSeenMs: Long,
) {
    fun primaryLink(): LinkKind? = endpoints.minByOrNull { it.kind.priority }?.kind

    fun primaryHost(): String? = endpoints.minByOrNull { it.kind.priority }?.let { "${it.host}:${it.port}" }
}

data class FileMeta(
    val relPath: String,
    val size: Long,
    val sha256: String,
)

enum class TransferDirection {
    SEND,
    RECEIVE,
}

enum class PairStage {
    CONNECTING,
    WAITING_FOR_APPROVAL,
}

data class PairProgress(
    val target: String,
    val peerFp: String?,
    val stage: PairStage,
    val sasCode: String?,
)

data class TransferProgress(
    val transferId: String,
    val peerName: String,
    val direction: TransferDirection,
    val currentFile: String,
    val filesDone: Int,
    val filesTotal: Int,
    val bytesDone: Long,
    val bytesTotal: Long,
    val finished: Boolean,
    val error: String? = null,
    val saved: List<String> = emptyList(),
    val fileBytesDone: Long = 0L,
    val fileBytesTotal: Long = 0L,
) {
    val fraction: Double
        get() = if (finished && error == null) 1.0 else share(bytesDone, bytesTotal)

    val fileLabel: String
        get() {
            val name = currentFile.substringAfterLast('/')
            return if (filesTotal > 1) "(${filesDone + 1}/$filesTotal) $name" else name
        }

    val fileFraction: Double
        get() = share(fileBytesDone, fileBytesTotal)
}

data class Batch(val number: Int, val total: Int)

private fun share(done: Long, total: Long): Double =
    if (total <= 0L) 0.0 else (done.toDouble() / total).coerceIn(0.0, 1.0)

enum class ActivityKind(val label: String) {
    FILE_SENT("Sent"),
    FILE_RECEIVED("Received"),
    CLIPBOARD_SENT("Clip Out"),
    CLIPBOARD_RECEIVED("Clip In"),
    URL_SENT("Link Out"),
    URL_RECEIVED("Link In"),
    NOTE_SENT("Note Out"),
    NOTE_RECEIVED("Note In"),
    PAIRED("Paired"),
}

data class ActivityItem(
    val id: Long,
    val timestampMs: Long,
    val peerName: String,
    val kind: ActivityKind,
    val summary: String,
    val detail: String,
    val locations: List<String> = emptyList(),
    val fullText: String? = null,
)

sealed class PendingKind {
    data object Pair : PendingKind()

    data object ConfirmPair : PendingKind()
    data class FileOffer(
        val transferId: String,
        val files: List<FileMeta>,
        val totalBytes: Long,
    ) : PendingKind()
}

data class PendingRequest(
    val id: Long,
    val peerName: String,
    val peerOs: OsKind,
    val peerFp: String,
    val sasCode: String,
    val kind: PendingKind,
)

data class AppConfig(
    val deviceName: String = "Android",
    val port: Int = DroplineConstants.DEFAULT_PORT,
    val autoAcceptPaired: Boolean = true,
    val receiveInBackground: Boolean = true,
    val photoFolders: Set<String> = setOf(CAMERA_FOLDER),
    val checkForUpdates: Boolean = true,
)

data class NetworkIps(
    val lanIp: String?,
    val tailscaleIp: String?,
)

fun choosePeer(peers: List<DiscoveredPeer>, selected: String?, byUser: Boolean): String? {
    val current = peers.firstOrNull { it.fingerprint.equals(selected, ignoreCase = true) }
    if (current != null && (byUser || (current.paired && current.online))) return selected
    return (peers.firstOrNull { it.paired && it.online } ?: peers.firstOrNull { it.paired })?.fingerprint
}

fun clipTargets(peers: List<DiscoveredPeer>): List<DiscoveredPeer> {
    val paired = peers.filter { it.paired }
    return paired.filter { it.online }.ifEmpty { paired }
}

fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return bytesToHex(digest)
}

fun bytesToHex(bytes: ByteArray): String {
    val lut = "0123456789abcdef"
    val out = StringBuilder(bytes.size * 2)
    for (b in bytes) {
        val v = b.toInt() and 0xff
        out.append(lut[v ushr 4])
        out.append(lut[v and 0x0f])
    }
    return out.toString()
}

fun shortFingerprint(fp: String): String {
    val clean = fp.filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        .take(8)
        .uppercase(Locale.ROOT)
    return when {
        clean.length == 8 -> "${clean.substring(0, 4)}-${clean.substring(4, 8)}"
        clean.isEmpty() -> "UNKNOWN"
        else -> clean
    }
}

fun formatBytes(bytes: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble().coerceAtLeast(0.0)
    var idx = 0
    while (value >= 1024.0 && idx < units.lastIndex) {
        value /= 1024.0
        idx++
    }
    return when {
        idx == 0 -> "$bytes B"
        value >= 100.0 -> String.format(Locale.US, "%.0f %s", value, units[idx])
        else -> String.format(Locale.US, "%.1f %s", value, units[idx])
    }
}

private val PART_NAME = Regex("""\.\d+-\d+\.part""")

fun removeAbandonedParts(dir: File) {
    dir.listFiles { file -> file.isFile && PART_NAME.matches(file.name) }?.forEach { it.delete() }
}

fun reserveFile(dir: File, name: String): File {
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    return generateSequence(1) { it + 1 }
        .map { n -> File(dir, if (n == 1) name else "$stem ($n)$ext") }
        .first { it.createNewFile() }
}

private val WINDOWS_RESERVED_STEMS: Set<String> = buildSet {
    addAll(listOf("CON", "PRN", "AUX", "NUL"))
    for (n in 1..9) {
        add("COM$n")
        add("LPT$n")
    }
}

internal fun isWindowsReservedName(segment: String): Boolean {
    val stem = segment.substringBefore('.').trimEnd().uppercase(Locale.ROOT)
    return stem in WINDOWS_RESERVED_STEMS
}

/**
 * Turns a relative path advertised by a peer into something safe to write under a receive folder,
 * matching `dropline-core`: no absolute paths, no `..`, no Windows device names, and no trailing
 * dots or spaces (which Windows would silently drop) in any segment.
 */
fun sanitizeRelPath(raw: String): String? {
    if (raw.isEmpty() || raw.contains('\u0000')) return null
    val normalized = raw.replace('\\', '/')
    if (normalized.startsWith('/')) return null
    val parts = mutableListOf<String>()
    for (seg in normalized.split('/')) {
        if (seg.isEmpty()) continue
        // Windows drops trailing dots and spaces, so ".. " would become ".." there: refuse instead.
        val trimmed = seg.trimEnd('.', ' ')
        if (trimmed == ".") continue
        if (trimmed == "..") return null
        if (trimmed.isBlank() || isWindowsReservedName(trimmed)) return null
        parts.add(trimmed.replace(':', '_'))
    }
    return if (parts.isEmpty()) null else parts.joinToString("/")
}

fun validateOpenUrl(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.length > 4096) return null
    if (trimmed.any { it.isISOControl() || it.isWhitespace() }) return null
    val lower = trimmed.lowercase(Locale.ROOT)
    if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
    return trimmed
}

fun parseHostPort(raw: String, defaultPort: Int = DroplineConstants.DEFAULT_PORT): Pair<String, Int>? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith('[')) {
        val close = trimmed.indexOf(']')
        if (close <= 1) return null
        val host = trimmed.substring(1, close)
        val after = trimmed.substring(close + 1)
        val port = if (after.startsWith(':')) {
            after.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        } else {
            defaultPort
        }
        return host to port
    }
    val colon = trimmed.lastIndexOf(':')
    if (colon > 0 && trimmed.indexOf(':') == colon) {
        val port = trimmed.substring(colon + 1).toIntOrNull()
        if (port != null && port in 1..65535) {
            return trimmed.substring(0, colon) to port
        }
    }
    return trimmed to defaultPort
}

fun detectNetworkIps(): NetworkIps {
    val candidates = mutableListOf<Pair<String, String>>()
    try {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return NetworkIps(null, null)
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                val host = addr.hostAddress ?: continue
                candidates.add(iface.name to host)
            }
        }
    } catch (_: Exception) {
    }
    return selectBestNetworkIps(candidates)
}

fun selectBestNetworkIps(candidates: List<Pair<String, String>>): NetworkIps {
    var bestLan: Pair<Int, String>? = null
    var tsIp: String? = null
    for ((ifaceName, host) in candidates) {
        val parts = host.split('.')
        if (parts.size != 4) continue
        val b0 = parts[0].toIntOrNull() ?: continue
        val b1 = parts[1].toIntOrNull() ?: continue
        val b2 = parts[2].toIntOrNull() ?: continue
        val b3 = parts[3].toIntOrNull() ?: continue
        if (b0 !in 0..255 || b1 !in 0..255 || b2 !in 0..255 || b3 !in 0..255) continue
        if (b0 == 100 && b1 in 64..127) {
            // Mobile carriers hand out addresses from the same range.
            if (isCellularIface(ifaceName)) continue
            if (tsIp == null) tsIp = host
        } else if (isPrivateIpv4(b0, b1) && !isIgnoredAndroidLanIface(ifaceName)) {
            val lower = ifaceName.lowercase(Locale.ROOT)
            val ifaceScore = if (lower.startsWith("wlan") || lower.startsWith("eth")) 100 else 20
            val subnetScore = when {
                b0 == 192 && b1 == 168 -> 30
                b0 == 172 && b1 in 16..31 -> 20
                else -> 10
            }
            val score = ifaceScore + subnetScore
            if (bestLan == null || score > bestLan.first) {
                bestLan = score to host
            }
        }
    }
    return NetworkIps(bestLan?.second, tsIp)
}

private val CELLULAR_IFACE_PREFIXES = listOf("rmnet", "v4-rmnet", "ccmni", "clat", "pdp")
private val IGNORED_LAN_IFACE_PREFIXES = listOf(
    "tun", "tap", "wg", "tailscale", "mullvad", "proton",
    "dummy", "lo", "docker", "br-", "veth",
)
private val IGNORED_LAN_IFACE_SUBSTRINGS = listOf("vpn", "wireguard", "mullvad", "proton")

private fun isCellularIface(name: String): Boolean {
    val lower = name.trim().lowercase(Locale.ROOT)
    return CELLULAR_IFACE_PREFIXES.any { lower.startsWith(it) }
}

private fun isIgnoredAndroidLanIface(name: String): Boolean {
    if (isCellularIface(name)) return true
    val lower = name.trim().lowercase(Locale.ROOT)
    if (IGNORED_LAN_IFACE_PREFIXES.any { lower.startsWith(it) }) return true
    return IGNORED_LAN_IFACE_SUBSTRINGS.any { lower.contains(it) }
}

private fun isPrivateIpv4(b0: Int, b1: Int): Boolean {
    return b0 == 10 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168)
}
