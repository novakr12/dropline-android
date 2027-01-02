package io.github.novakr12.dropline.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.Inet4Address
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

private const val MAX_NSD_NAME_BYTES = 250

/** Android refuses attributes of 255 bytes or more, key included. */
internal fun nsdName(name: String): String {
    if (name.toByteArray(StandardCharsets.UTF_8).size <= MAX_NSD_NAME_BYTES) return name
    var usedBytes = 0
    var endIndex = 0
    while (endIndex < name.length) {
        val cp = Character.codePointAt(name, endIndex)
        val cpBytes = when {
            cp <= 0x7F -> 1
            cp <= 0x7FF -> 2
            cp <= 0xFFFF -> 3
            else -> 4
        }
        if (usedBytes + cpBytes > MAX_NSD_NAME_BYTES) break
        usedBytes += cpBytes
        endIndex += Character.charCount(cp)
    }
    return name.substring(0, endIndex)
}

class NsdDiscovery(
    context: Context,
    private val engine: DroplineEngine,
) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val executor = Executors.newSingleThreadExecutor()
    private val serviceToFp = ConcurrentHashMap<String, String>()
    private val legacyQueue = ArrayDeque<NsdServiceInfo>()
    private val activeCallbacks = mutableSetOf<Any>()

    @Volatile
    private var running = false
    private var resolvingLegacy = false
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    @Synchronized
    fun start() {
        val mgr = nsd ?: return
        if (running) return
        running = true

        val cfg = engine.config.value
        val shortId = engine.identity.deviceId.take(8)
        val info = NsdServiceInfo().apply {
            serviceName = "dropline-$shortId"
            serviceType = DroplineConstants.MDNS_SERVICE_TYPE
            port = engine.listeningPort
            setAttribute("id", engine.identity.deviceId)
            setAttribute("name", nsdName(cfg.deviceName))
            setAttribute("os", OsKind.ANDROID.wire)
            setAttribute("fp", engine.identity.fingerprint)
            setAttribute("v", DroplineConstants.PROTOCOL_VERSION.toString())
        }

        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = regListener
        try {
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener)
        } catch (_: Exception) {
        }

        val discListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.startsWith("_dropline._tcp")) return
                if (service.serviceName == "dropline-$shortId") return
                resolve(mgr, service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                serviceToFp.remove(service.serviceName)?.let { fp ->
                    engine.markPeerOffline(fp)
                }
            }
        }
        discoveryListener = discListener
        try {
            mgr.discoverServices(DroplineConstants.MDNS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener)
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun restart() {
        stop()
        start()
    }

    // Use ServiceInfoCallback on Android 14+ and fall back to a serialized queue on older
    // versions where concurrent NsdManager.resolveService calls fail.
    private fun resolve(mgr: NsdManager, service: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val cb = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        synchronized(this@NsdDiscovery) { activeCallbacks.remove(this) }
                    }

                    override fun onServiceUpdated(info: NsdServiceInfo) {
                        onResolved(info)
                        synchronized(this@NsdDiscovery) { activeCallbacks.remove(this) }
                        try {
                            mgr.unregisterServiceInfoCallback(this)
                        } catch (_: Exception) {
                        }
                    }

                    override fun onServiceLost() {}
                    override fun onServiceInfoCallbackUnregistered() {
                        synchronized(this@NsdDiscovery) { activeCallbacks.remove(this) }
                    }
                }
                synchronized(this) { activeCallbacks.add(cb) }
                mgr.registerServiceInfoCallback(service, executor, cb)
            } catch (_: Exception) {
            }
        } else {
            synchronized(this) {
                legacyQueue.addLast(service)
                pumpLegacyQueue(mgr)
            }
        }
    }

    private fun pumpLegacyQueue(mgr: NsdManager) {
        if (resolvingLegacy || !running) return
        val next = legacyQueue.pollFirst() ?: return
        resolvingLegacy = true
        @Suppress("DEPRECATION")
        try {
            mgr.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        synchronized(this@NsdDiscovery) {
                            resolvingLegacy = false
                            pumpLegacyQueue(mgr)
                        }
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        onResolved(serviceInfo)
                        synchronized(this@NsdDiscovery) {
                            resolvingLegacy = false
                            pumpLegacyQueue(mgr)
                        }
                    }
                },
            )
        } catch (_: Exception) {
            resolvingLegacy = false
            pumpLegacyQueue(mgr)
        }
    }

    private fun onResolved(info: NsdServiceInfo) {
        val attrs = info.attributes ?: return
        val id = attrs["id"]?.toString(StandardCharsets.UTF_8) ?: return
        if (id == engine.identity.deviceId) return
        val fp = attrs["fp"]?.toString(StandardCharsets.UTF_8)?.lowercase() ?: return
        val name = attrs["name"]?.toString(StandardCharsets.UTF_8) ?: info.serviceName
        val os = OsKind.parse(attrs["os"]?.toString(StandardCharsets.UTF_8))

        val hostAddr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
                ?: info.hostAddresses.firstOrNull { !it.isLoopbackAddress }?.hostAddress
        } else {
            @Suppress("DEPRECATION")
            info.host?.hostAddress
        } ?: return

        serviceToFp[info.serviceName] = fp
        engine.recordDiscoveredPeer(
            deviceId = id,
            name = name,
            os = os,
            fingerprint = fp,
            endpoint = PeerEndpoint(hostAddr, info.port, LinkKind.LAN),
        )
    }

    @Synchronized
    fun stop() {
        val mgr = nsd ?: return
        if (!running) return
        running = false
        legacyQueue.clear()
        resolvingLegacy = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for (cb in activeCallbacks.toList()) {
                try {
                    mgr.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                } catch (_: Exception) {
                }
            }
            activeCallbacks.clear()
        }
        discoveryListener?.let {
            try {
                mgr.stopServiceDiscovery(it)
            } catch (_: Exception) {
            }
        }
        registrationListener?.let {
            try {
                mgr.unregisterService(it)
            } catch (_: Exception) {
            }
        }
        discoveryListener = null
        registrationListener = null
    }
}
