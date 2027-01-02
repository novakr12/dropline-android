package io.github.novakr12.dropline.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

// Write to a sibling temp file, fsync, and rename so a crash mid-write never truncates config or peers.
fun atomicWrite(file: File, bytes: ByteArray) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, ".${file.name}.tmp")
    try {
        tmp.outputStream().use {
            it.write(bytes)
            it.fd.sync()
        }
    } catch (e: IOException) {
        tmp.delete()
        throw e
    }
    if (!tmp.renameTo(file)) {
        try {
            file.writeBytes(bytes)
        } finally {
            tmp.delete()
        }
    }
}

class PeerStorage(private val dir: File) {
    private val configFile = File(dir, "config.json")
    private val peersFile = File(dir, "peers.json")

    fun loadConfig(defaultName: String): AppConfig {
        if (!configFile.exists()) return AppConfig(deviceName = defaultName)
        return try {
            val obj = JSONObject(configFile.readText(StandardCharsets.UTF_8))
            AppConfig(
                deviceName = obj.optString("device_name").ifBlank { defaultName },
                port = obj.optInt("port", DroplineConstants.DEFAULT_PORT).takeIf { it in 1..65535 }
                    ?: DroplineConstants.DEFAULT_PORT,
                autoAcceptPaired = obj.optBoolean("auto_accept_paired", true),
                receiveInBackground = obj.optBoolean("receive_in_background", true),
                photoFolders = obj.optJSONArray("photo_folders").toStringSet().ifEmpty { setOf(CAMERA_FOLDER) },
                checkForUpdates = obj.optBoolean("check_for_updates", true),
            )
        } catch (_: Exception) {
            backUpDamaged(configFile)
            AppConfig(deviceName = defaultName)
        }
    }

    fun saveConfig(cfg: AppConfig) {
        val obj = JSONObject().apply {
            put("device_name", cfg.deviceName)
            put("port", cfg.port)
            put("auto_accept_paired", cfg.autoAcceptPaired)
            put("receive_in_background", cfg.receiveInBackground)
            put("photo_folders", JSONArray(cfg.photoFolders.toList()))
            put("check_for_updates", cfg.checkForUpdates)
        }
        atomicWrite(configFile, obj.toString(2).toByteArray(StandardCharsets.UTF_8))
    }

    fun loadPeers(): List<TrustedPeer> {
        if (!peersFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(peersFile.readText(StandardCharsets.UTF_8))
            val out = mutableListOf<TrustedPeer>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    TrustedPeer(
                        deviceId = o.getString("device_id"),
                        name = o.getString("name"),
                        os = OsKind.parse(o.optString("os")),
                        fingerprint = o.getString("fingerprint"),
                        lanIp = DroplineProtocol.optNonEmpty(o, "lan_ip"),
                        directIp = DroplineProtocol.optNonEmpty(o, "direct_ip"),
                        tailscaleIp = DroplineProtocol.optNonEmpty(o, "tailscale_ip"),
                        magicDns = DroplineProtocol.optNonEmpty(o, "magic_dns"),
                        port = o.optInt("port", DroplineConstants.DEFAULT_PORT),
                        pairedAtMs = o.optLong("paired_at_ms", 0L),
                    )
                )
            }
            out
        } catch (_: Exception) {
            backUpDamaged(peersFile)
            emptyList()
        }
    }

    private fun backUpDamaged(file: File) {
        file.renameTo(File(dir, "${file.name}.corrupt.${System.currentTimeMillis()}"))
    }

    fun savePeers(peers: List<TrustedPeer>) {
        val arr = JSONArray()
        for (p in peers) {
            arr.put(
                JSONObject().apply {
                    put("device_id", p.deviceId)
                    put("name", p.name)
                    put("os", p.os.wire)
                    put("fingerprint", p.fingerprint)
                    put("lan_ip", p.lanIp ?: JSONObject.NULL)
                    put("direct_ip", p.directIp ?: JSONObject.NULL)
                    put("tailscale_ip", p.tailscaleIp ?: JSONObject.NULL)
                    put("magic_dns", p.magicDns ?: JSONObject.NULL)
                    put("port", p.port)
                    put("paired_at_ms", p.pairedAtMs)
                }
            )
        }
        atomicWrite(peersFile, arr.toString(2).toByteArray(StandardCharsets.UTF_8))
    }
}

private fun JSONArray?.toStringSet(): Set<String> =
    if (this == null) emptySet() else (0 until length()).mapTo(mutableSetOf()) { getString(it) }
