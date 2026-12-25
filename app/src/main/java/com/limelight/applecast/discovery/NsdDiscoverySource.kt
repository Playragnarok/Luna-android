package com.limelight.applecast.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.limelight.LimeLog
import com.limelight.applecast.stream.AppleCastProtocol
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Layer 1 mDNS discovery for `_applecast._tcp.` using Android NsdManager.
 * Handles MulticastLock on API <= 33 and uses registerServiceInfoCallback on API 34+
 * (falling back to serialized resolveService on older Android versions).
 */
class NsdDiscoverySource(
    context: Context,
    private val onServiceResolved: (host: String, port: Int, serviceName: String) -> Unit,
    private val onServiceLost: (serviceName: String) -> Unit
) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val running = AtomicBoolean(false)
    private val resolving = AtomicBoolean(false)
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val callbackExecutor: Executor = Executors.newSingleThreadExecutor()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val activeServiceCallbacks = mutableMapOf<String, NsdManager.ServiceInfoCallback>()

    fun start() {
        val manager = nsdManager ?: return
        if (!running.compareAndSet(false, true)) return

        acquireMulticastLockIfNeeded()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                LimeLog.warning("NSD start discovery failed: $errorCode")
                running.set(false)
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
                LimeLog.warning("NSD stop discovery failed: $errorCode")
            }

            override fun onDiscoveryStarted(serviceType: String?) {
                LimeLog.info("NSD discovery started for $serviceType")
            }

            override fun onDiscoveryStopped(serviceType: String?) {
                LimeLog.info("NSD discovery stopped for $serviceType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!running.get()) return
                val type = serviceInfo.serviceType ?: return
                if (!type.contains("_applecast._tcp")) return

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    registerInfoCallbackApi34(manager, serviceInfo)
                } else {
                    resolveQueue.offer(serviceInfo)
                    drainLegacyResolveQueue(manager)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    synchronized(activeServiceCallbacks) {
                        activeServiceCallbacks.remove(name)?.let { cb ->
                            runCatching { manager.unregisterServiceInfoCallback(cb) }
                        }
                    }
                }
                onServiceLost(name)
            }
        }

        discoveryListener = listener
        try {
            manager.discoverServices(
                AppleCastProtocol.SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener
            )
        } catch (e: Exception) {
            LimeLog.warning("NSD discoverServices threw: ${e.message}")
            running.set(false)
            releaseMulticastLock()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val manager = nsdManager
        resolveQueue.clear()

        if (manager != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                synchronized(activeServiceCallbacks) {
                    activeServiceCallbacks.values.forEach { cb ->
                        runCatching { manager.unregisterServiceInfoCallback(cb) }
                    }
                    activeServiceCallbacks.clear()
                }
            }
            discoveryListener?.let { listener ->
                runCatching { manager.stopServiceDiscovery(listener) }
            }
        }
        discoveryListener = null
        releaseMulticastLock()
    }

    private fun registerInfoCallbackApi34(manager: NsdManager, serviceInfo: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val name = serviceInfo.serviceName ?: return
        synchronized(activeServiceCallbacks) {
            if (activeServiceCallbacks.containsKey(name)) return
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    LimeLog.warning("NSD ServiceInfoCallback registration failed for $name: $errorCode")
                }

                override fun onServiceUpdated(updated: NsdServiceInfo) {
                    val addresses = updated.hostAddresses
                    val ipv4 = addresses.firstOrNull { it.address.size == 4 }?.hostAddress
                        ?: addresses.firstOrNull()?.hostAddress
                    if (!ipv4.isNullOrBlank()) {
                        onServiceResolved(ipv4, updated.port, updated.serviceName ?: name)
                    }
                }

                override fun onServiceLost() {
                    onServiceLost(name)
                }

                override fun onServiceInfoCallbackUnregistered() {}
            }
            try {
                manager.registerServiceInfoCallback(serviceInfo, callbackExecutor, cb)
                activeServiceCallbacks[name] = cb
            } catch (e: Exception) {
                LimeLog.warning("NSD registerServiceInfoCallback failed: ${e.message}")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun drainLegacyResolveQueue(manager: NsdManager) {
        if (!resolving.compareAndSet(false, true)) return
        val next = resolveQueue.poll()
        if (next == null) {
            resolving.set(false)
            return
        }
        try {
            manager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    resolving.set(false)
                    if (running.get()) drainLegacyResolveQueue(manager)
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val host = serviceInfo.host?.hostAddress
                    if (!host.isNullOrBlank()) {
                        onServiceResolved(host, serviceInfo.port, serviceInfo.serviceName ?: host)
                    }
                    resolving.set(false)
                    if (running.get()) drainLegacyResolveQueue(manager)
                }
            })
        } catch (e: Exception) {
            LimeLog.warning("NSD resolveService failed: ${e.message}")
            resolving.set(false)
        }
    }

    private fun acquireMulticastLockIfNeeded() {
        // On Android 14+ NsdManager handles mDNS without requiring app MulticastLock
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        try {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("AppleCastMdnsLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        } catch (e: SecurityException) {
            LimeLog.warning("MulticastLock unavailable: ${e.message}")
        } catch (e: Exception) {
            LimeLog.warning("MulticastLock error: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {}
    }
}
