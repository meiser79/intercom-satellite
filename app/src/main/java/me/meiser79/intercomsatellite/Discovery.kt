package me.meiser79.intercomsatellite

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.Inet4Address
import java.net.NetworkInterface
import android.os.Build
import java.util.ArrayDeque
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

internal class Discovery(c: Context, private val engine: Engine) {
    private val nsd = c.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var gateway: NsdManager.DiscoveryListener? = null
    private var monitors: NsdManager.DiscoveryListener? = null
    private val queue = ArrayDeque<NsdServiceInfo>()

    /** Services seen on the network, by name, resolved again now and then. */
    private val known = HashMap<String, NsdServiceInfo>()
    /** The resolve under way; null when none is. */
    private var resolving: NsdManager.ResolveListener? = null
    @Volatile private var stopped = false

    fun start() {
        // No multicast lock: NsdManager answers the kiosks' queries while the phone sleeps.
        val own = "ks-" + engine.config.id()
        val info =
            NsdServiceInfo().apply {
                serviceType = "_kiosk-satellite._tcp."
                serviceName = own
                port = 2324
                setAttribute("id", engine.config.id())
                setAttribute("name", engine.config.name())
                setAttribute("version", engine.appVersion)
                setAttribute("port", "2324")
                // Whether calls to this intercom use TLS: the gateway names the matching port to it.
                setAttribute("tls", if (engine.config.tls()) "1" else "0")
            }
        val registered =
            object : NsdManager.RegistrationListener {
                override fun onRegistrationFailed(i: NsdServiceInfo?, e: Int) {
                    engine.detail = engine.msg.get(R.string.err_visibility_failed)
                    engine.changed()
                }

                override fun onUnregistrationFailed(i: NsdServiceInfo?, e: Int) {}

                override fun onServiceRegistered(i: NsdServiceInfo?) {}

                override fun onServiceUnregistered(i: NsdServiceInfo?) {}
            }
        registration = registered
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registered)
        val kiosks =
            object : Listener() {
                override fun onStartDiscoveryFailed(s: String?, e: Int) {
                    engine.detail = engine.msg.get(R.string.err_discovery_failed)
                    engine.changed()
                }

                override fun onServiceLost(i: NsdServiceInfo) {
                    synchronized(this@Discovery) { known.remove(i.serviceName) }
                    if (!stopped) engine.lost(i.serviceName)
                }

                override fun onServiceFound(i: NsdServiceInfo) {
                    // Android renames this phone's service to "<name> (2)" when the name seems
                    // taken, such as by its own earlier announcement after a network change.
                    if (i.serviceName == own || i.serviceName.startsWith("$own (")) return
                    synchronized(this@Discovery) { known[i.serviceName] = i }
                    enqueue(i)
                }
            }
        discovery = kiosks
        nsd.discoverServices("_kiosk-satellite._tcp.", NsdManager.PROTOCOL_DNS_SD, kiosks)
        // The gateway app announces its slug; the relay needs it away from home.
        val gateways =
            object : Listener() {
                override fun onServiceFound(i: NsdServiceInfo) {
                    enqueue(i)
                }
            }
        gateway = gateways
        nsd.discoverServices("_intercom-gw._tcp.", NsdManager.PROTOCOL_DNS_SD, gateways)
        // The baby monitors: the kiosks' plugins, phones that send, and the gateway for a phone
        // that sends away from home. Kiosks in the list find their room's port here by its name.
        val rooms =
            object : Listener() {
                override fun onServiceLost(i: NsdServiceInfo) {
                    synchronized(this@Discovery) { known.remove(BM + i.serviceName) }
                    if (!stopped) engine.monitorLost(i.serviceName)
                    sameKiosk(i)
                }

                override fun onServiceFound(i: NsdServiceInfo) {
                    synchronized(this@Discovery) { known[BM + i.serviceName] = i }
                    enqueue(i)
                    sameKiosk(i)
                }
            }
        monitors = rooms
        nsd.discoverServices(MonitorSender.SERVICE, NsdManager.PROTOCOL_DNS_SD, rooms)
    }

    /**
     * The gateway announces a kiosk's baby monitor as "bm-<id>" next to its kiosk as "ks-<id>",
     * the name the kiosk has at home too. Android reports the new "bm-" name, not the kiosk's
     * known one, so the kiosk is resolved again as the gateway takes it over or gives it back.
     */
    private fun sameKiosk(i: NsdServiceInfo) {
        if (i.serviceName.startsWith("bm-")) again("ks-" + i.serviceName.removePrefix("bm-"))
    }

    /** A discovery listener that leaves out what it is not told. */
    private abstract class Listener : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(s: String?) {}

        override fun onDiscoveryStopped(s: String?) {}

        override fun onStartDiscoveryFailed(s: String?, e: Int) {}

        override fun onStopDiscoveryFailed(s: String?, e: Int) {}

        override fun onServiceLost(i: NsdServiceInfo) {}
    }

    /**
     * Resolves the known services again. Android reports a service once, so a device that comes
     * back at another address or port, or after it was dropped as unreachable, shows up only this
     * way.
     */
    @Synchronized
    fun again() {
        for (i in known.values)
            if (queue.none { it.serviceName == i.serviceName }) enqueue(i)
    }

    /**
     * Resolves one known service again now, such as a kiosk that came back at another address:
     * Android does not report it anew when the gateway or the kiosk itself announces it again.
     */
    @Synchronized
    fun again(service: String) {
        val i = known[service] ?: return
        if (queue.none { it.serviceName == service }) enqueue(i)
    }

    @Synchronized
    fun enqueue(i: NsdServiceInfo) {
        if (stopped || queue.size > 64) return
        queue.add(i)
        next()
    }

    /**
     * Resolves the next service in the queue, one at a time. A resolve that never answers, e.g. on
     * a network that went away, is given up after a while, as it would hold up all others.
     */
    @Synchronized
    fun next() {
        if (stopped || resolving != null || queue.isEmpty()) return
        val listener =
            object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo?, e: Int) {
                    done(this)
                }

                override fun onServiceResolved(i: NsdServiceInfo) {
                    if (!done(this)) return
                    @Suppress("DEPRECATION") val host = i.host
                    if (stopped) return
                    if (i.serviceName.startsWith("intercom-gw-")) {
                        engine.gatewayFound(attr(i, "slug"))
                    } else if (host != null) {
                        val p = Peer(host.hostAddress!!, i.port, "1" == attr(i, "tls"))
                        p.id = attr(i, "id")
                        p.name = attr(i, "name")
                        if (i.serviceType.contains("_intercom-bm")) {
                            // The room's name, as the service name may be cut or made unique.
                            val name = attr(i, "name").ifEmpty { i.serviceName }
                            if (name != engine.config.name()) engine.monitorFound(i.serviceName, name, host.hostAddress!!, i.port)
                        } else engine.found(i.serviceName, p)
                    }
                }
            }
        resolving = listener
        @Suppress("DEPRECATION") // its successor needs Android 14
        nsd.resolveService(queue.remove(), listener)
        try {
            engine.timer.schedule(
                {
                    if (done(listener) && Build.VERSION.SDK_INT >= 34)
                        try {
                            nsd.stopServiceResolution(listener)
                        } catch (ignored: Exception) {
                        }
                },
                RESOLVE_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
        } catch (ignored: RejectedExecutionException) {
        }
    }

    /**
     * Ends the given resolve and starts the next one.
     *
     * @return whether it was still the one under way, rather than given up or ended before
     */
    @Synchronized
    private fun done(listener: NsdManager.ResolveListener): Boolean {
        if (resolving !== listener) return false
        resolving = null
        next()
        return true
    }

    private fun attr(i: NsdServiceInfo, k: String): String =
        i.attributes[k]?.toString(Charsets.UTF_8) ?: ""

    fun stop() {
        stopped = true
        try {
            discovery?.let { nsd.stopServiceDiscovery(it) }
        } catch (ignored: Exception) {
        }
        try {
            gateway?.let { nsd.stopServiceDiscovery(it) }
        } catch (ignored: Exception) {
        }
        try {
            monitors?.let { nsd.stopServiceDiscovery(it) }
        } catch (ignored: Exception) {
        }
        try {
            registration?.let { nsd.unregisterService(it) }
        } catch (ignored: Exception) {
        }
    }

    companion object {
        /** Keeps the baby monitors apart from the kiosks among the services seen. */
        private const val BM = "bm:"

        /** How long a resolve may take; a kiosk on the same network answers within a second. */
        const val RESOLVE_TIMEOUT_MS = 10000L

        /**
         * The phone's address on the local network: Wi-Fi or Ethernet first, otherwise a VPN that
         * may lead home. Mobile data alone has none, since kiosks cannot reach it.
         */
        fun localIp(): String = address("wlan", "eth").ifEmpty { address("tun", "wg", "ppp", "ipsec") }

        private fun address(vararg prefixes: String): String {
            try {
                for (n in NetworkInterface.getNetworkInterfaces()) {
                    if (!n.isUp || n.isLoopback) continue
                    for (prefix in prefixes) {
                        if (!n.name.startsWith(prefix)) continue
                        for (a in n.inetAddresses)
                            if (a is Inet4Address) return a.hostAddress ?: continue
                    }
                }
            } catch (ignored: Exception) {
            }
            return ""
        }
    }
}
