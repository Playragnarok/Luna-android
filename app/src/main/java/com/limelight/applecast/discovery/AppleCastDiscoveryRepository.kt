package com.limelight.applecast.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.limelight.applecast.data.AppleCastSettings
import com.limelight.applecast.stream.AppleCastProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.Collections

/**
 * Orchestrates Hybrid Discovery:
 * - Layer 1: mDNS + optional LAN /24 Subnet
 * - Layer 2: Tailscale + NetBird APIs + optional VPN /24 around own tunnel IP
 * - Layer 3: Manual IP / MagicDNS + remembered lastHostAddress
 * Exposes deduplicated, lowest-RTT ranked hosts and actionable diagnostics via StateFlow.
 */
class AppleCastDiscoveryRepository(
    context: Context
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prober = AppleCastHttpProber()
    private val subnetScanner = SubnetScanner(prober, maxConcurrency = 28)
    private val vpnPeers = VpnPeerSources()

    private val stateMutex = Mutex()
    private val endpointsByKey = LinkedHashMap<String, AppleCastEndpoint>()
    private val mdnsServiceToAddress = mutableMapOf<String, String>()

    private val _hosts = MutableStateFlow<List<AppleCastHost>>(emptyList())
    val hosts: StateFlow<List<AppleCastHost>> = _hosts.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _statusMessage = MutableStateFlow("")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private var nsdSource: NsdDiscoverySource? = null
    private var activeSettings: AppleCastSettings = AppleCastSettings()
    private var refreshJob: Job? = null
    private var periodicJob: Job? = null

    fun start(settings: AppleCastSettings) {
        activeSettings = settings
        stopNsd()

        if (settings.enableMdns) {
            nsdSource = NsdDiscoverySource(
                context = appContext,
                onServiceResolved = { host, servicePort, serviceName ->
                    mdnsServiceToAddress[serviceName] = host
                    scope.launch {
                        val route = detectLocalRouteType()
                        val primaryPort = if (servicePort > 0) servicePort else AppleCastProtocol.INFO_PORT
                        var ep = prober.probe(
                            address = host,
                            port = primaryPort,
                            routeHint = route,
                            isVpnOrManual = route == RouteType.VPN
                        )
                        if (ep == null && primaryPort != AppleCastProtocol.INFO_PORT) {
                            ep = prober.probe(
                                address = host,
                                port = AppleCastProtocol.INFO_PORT,
                                routeHint = route,
                                isVpnOrManual = route == RouteType.VPN
                            )
                        }
                        if (ep != null) {
                            upsertEndpoint(ep)
                        }
                    }
                },
                onServiceLost = { serviceName ->
                    val addr = mdnsServiceToAddress.remove(serviceName)
                    if (addr != null) {
                        scope.launch { removeEndpointByAddress(addr) }
                    }
                }
            ).also { it.start() }
        }

        triggerRefresh(settings)

        periodicJob?.cancel()
        periodicJob = scope.launch {
            while (isActive) {
                delay(PERIODIC_REFRESH_MS)
                runDiscoveryPass(activeSettings, includeSubnet = false)
            }
        }
    }

    fun updateSettings(settings: AppleCastSettings) {
        val mdnsChanged = activeSettings.enableMdns != settings.enableMdns
        activeSettings = settings
        if (mdnsChanged) {
            start(settings)
        } else {
            triggerRefresh(settings)
        }
    }

    fun triggerRefresh(settings: AppleCastSettings = activeSettings) {
        activeSettings = settings
        if (settings.enableMdns && nsdSource == null) {
            start(settings)
            return
        }
        refreshJob?.cancel()
        refreshJob = scope.launch {
            runDiscoveryPass(
                settings,
                includeSubnet = settings.enableSubnetFallback || settings.enableVpnSubnetFallback
            )
        }
    }

    fun forgetAddress(address: String, settings: AppleCastSettings = activeSettings) {
        activeSettings = settings
        scope.launch {
            removeEndpointByAddress(address)
        }
    }

    /** Clears all cached discovered endpoints and re-scans from scratch using `settings`. */
    fun resetCacheAndRefresh(settings: AppleCastSettings) {
        activeSettings = settings
        refreshJob?.cancel()
        scope.launch {
            stateMutex.withLock {
                endpointsByKey.clear()
                mdnsServiceToAddress.clear()
                _hosts.value = emptyList()
                _statusMessage.value = ""
            }
            if (settings.enableMdns) {
                start(settings)
            } else {
                triggerRefresh(settings)
            }
        }
    }

    private suspend fun runDiscoveryPass(settings: AppleCastSettings, includeSubnet: Boolean) {
        _isScanning.value = true
        val diagnostics = Collections.synchronizedList(mutableListOf<String>())
        try {
            val localRoute = detectLocalRouteType()
            val vpnInfo = SubnetScanner.inspectActiveVpnNetworks(appContext)
            val vpnActive = vpnInfo.isActive

            val knownAddrs = stateMutex.withLock { endpointsByKey.values.map { it.address }.distinct() }
            val semaphore = Semaphore(16)

            coroutineScope {
                val tasks = mutableListOf<Job>()

                // Re-probe known endpoints to refresh RTT & online status
                tasks += launch {
                    knownAddrs.map { addr ->
                        async {
                            semaphore.withPermit {
                                val existingRoute = stateMutex.withLock {
                                    endpointsByKey.values.firstOrNull { it.address.equals(addr, true) }?.routeType
                                } ?: localRoute
                                val ep = prober.probe(
                                    address = addr,
                                    routeHint = existingRoute,
                                    isVpnOrManual = existingRoute == RouteType.VPN || existingRoute == RouteType.MANUAL
                                )
                                if (ep != null) {
                                    upsertEndpoint(ep)
                                } else {
                                    removeStaleEndpoint(addr)
                                }
                            }
                        }
                    }.awaitAll()
                }

                // Always re-probe remembered host addresses (lastHostAddress + recentHosts)
                // so previously connected VPN/LAN Macs reconnect without needing an API key.
                val rememberedAddrs = buildList {
                    val lastAddr = settings.lastHostAddress.trim()
                    if (lastAddr.isNotEmpty()) add(lastAddr)
                    addAll(settings.recentHosts.map { it.trim() }.filter { it.isNotEmpty() })
                }.distinct().filterNot { addr ->
                    knownAddrs.any { it.equals(addr, ignoreCase = true) } ||
                        settings.manualHosts.any { it.equals(addr, ignoreCase = true) }
                }
                if (rememberedAddrs.isNotEmpty()) {
                    tasks += launch {
                        rememberedAddrs.map { addr ->
                            async {
                                semaphore.withPermit {
                                    val routeHint = AppleCastHostAggregator.classifyRoute(addr, RouteType.MANUAL)
                                    val ep = prober.probe(
                                        address = addr,
                                        routeHint = routeHint,
                                        isVpnOrManual = true
                                    )
                                    if (ep != null) upsertEndpoint(ep)
                                }
                            }
                        }.awaitAll()
                    }
                }

                // Layer 3: Manual IP / MagicDNS
                if (settings.manualHosts.isNotEmpty()) {
                    tasks += launch {
                        settings.manualHosts.map { host ->
                            async {
                                semaphore.withPermit {
                                    val ep = prober.probe(
                                        address = host,
                                        routeHint = RouteType.MANUAL,
                                        isVpnOrManual = true
                                    )
                                    if (ep != null) upsertEndpoint(ep)
                                }
                            }
                        }.awaitAll()
                    }
                }

                // Layer 2: Tailscale online peers
                if (settings.tailscaleApiKey.isNotBlank()) {
                    tasks += launch {
                        val result = vpnPeers.fetchTailscaleOnlinePeers(
                            settings.tailscaleTailnet,
                            settings.tailscaleApiKey
                        )
                        if (result.error != null) {
                            diagnostics.add(result.error)
                        } else if (result.targets.isNotEmpty()) {
                            val found = result.targets.map { target ->
                                async {
                                    semaphore.withPermit {
                                        val ep = prober.probe(
                                            address = target,
                                            routeHint = RouteType.VPN,
                                            isVpnOrManual = true
                                        )
                                        if (ep != null) upsertEndpoint(ep)
                                        ep
                                    }
                                }
                            }.awaitAll().filterNotNull()
                            if (found.isEmpty() && result.peerCount > 0) {
                                diagnostics.add("Tailscale พบ ${result.peerCount} peers แต่ไม่ตอบ port ${AppleCastProtocol.INFO_PORT}")
                            }
                        }
                    }
                }

                // Layer 2: NetBird online peers
                if (settings.netbirdToken.isNotBlank()) {
                    tasks += launch {
                        val result = vpnPeers.fetchNetBirdOnlinePeers(
                            settings.netbirdBaseUrl,
                            settings.netbirdToken
                        )
                        if (result.error != null) {
                            diagnostics.add(result.error)
                        } else if (result.targets.isNotEmpty()) {
                            val found = result.targets.map { target ->
                                async {
                                    semaphore.withPermit {
                                        val ep = prober.probe(
                                            address = target,
                                            routeHint = RouteType.VPN,
                                            isVpnOrManual = true
                                        )
                                        if (ep != null) upsertEndpoint(ep)
                                        ep
                                    }
                                }
                            }.awaitAll().filterNotNull()
                            if (found.isEmpty() && result.peerCount > 0) {
                                diagnostics.add("NetBird พบ ${result.peerCount} peers แต่ไม่ตอบ port ${AppleCastProtocol.INFO_PORT}")
                            }
                        }
                    }
                }

                // Layer 1 Fallback: /24 LAN Subnet scan (opt-in)
                if (includeSubnet && settings.enableSubnetFallback) {
                    tasks += launch {
                        val lanRoute = if (localRoute == RouteType.VPN) RouteType.WIFI else localRoute
                        subnetScanner.scanCurrentSubnet(routeHint = lanRoute) { ep ->
                            scope.launch { upsertEndpoint(ep) }
                        }
                    }
                }

                // Layer 2 Fallback: /24 VPN Subnet scan around own tunnel IP + routed private /24s
                if (includeSubnet && settings.enableVpnSubnetFallback && vpnActive) {
                    tasks += launch {
                        val vpnFound = subnetScanner.scanCurrentVpnSubnet(appContext) { ep ->
                            scope.launch { upsertEndpoint(ep) }
                        }
                        if (vpnFound.isEmpty() && vpnInfo.localIps.isEmpty()) {
                            diagnostics.add("ไม่พบ VPN IPv4 สำหรับสแกน /24")
                        }
                    }
                }

                tasks.forEach { it.join() }
            }

            val hasVpnHost = stateMutex.withLock {
                endpointsByKey.values.any { it.routeType == RouteType.VPN }
            }
            if (vpnActive &&
                !hasVpnHost &&
                settings.tailscaleApiKey.isBlank() &&
                settings.netbirdToken.isBlank() &&
                diagnostics.isEmpty()
            ) {
                val ownIp = vpnInfo.localIps.firstOrNull()
                if (settings.enableVpnSubnetFallback && ownIp != null) {
                    diagnostics.add("VPN $ownIp ไม่พบใน /24 (ใส่ API Key หรือ Manual IP หากข้ามวง)")
                } else if (!settings.enableVpnSubnetFallback) {
                    diagnostics.add("พบ VPN แต่ยังไม่ได้ใส่ Tailscale/NetBird API Key")
                }
            }

            _statusMessage.value = diagnostics.distinct().joinToString(" • ")
        } finally {
            _isScanning.value = false
        }
    }

    private suspend fun upsertEndpoint(endpoint: AppleCastEndpoint) {
        val key = endpoint.address.lowercase()
        stateMutex.withLock {
            endpointsByKey[key] = endpoint
            _hosts.value = AppleCastHostAggregator.mergeAndRank(endpointsByKey.values)
        }
    }

    private suspend fun removeEndpointByAddress(address: String) {
        stateMutex.withLock {
            if (endpointsByKey.remove(address.lowercase()) != null) {
                _hosts.value = AppleCastHostAggregator.mergeAndRank(endpointsByKey.values)
            }
        }
    }

    private suspend fun removeStaleEndpoint(address: String) {
        val now = System.currentTimeMillis()
        stateMutex.withLock {
            val key = address.lowercase()
            val existing = endpointsByKey[key] ?: return
            if (now - existing.lastSeenEpochMs > STALE_TIMEOUT_MS) {
                endpointsByKey.remove(key)
                _hosts.value = AppleCastHostAggregator.mergeAndRank(endpointsByKey.values)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun detectLocalRouteType(): RouteType {
        return try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return RouteType.WIFI
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return RouteType.WIFI
                when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> RouteType.VPN
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> RouteType.LAN
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> RouteType.WIFI
                    else -> RouteType.WIFI
                }
            } else {
                val info = cm.activeNetworkInfo ?: return RouteType.WIFI
                when (info.type) {
                    ConnectivityManager.TYPE_VPN -> RouteType.VPN
                    ConnectivityManager.TYPE_ETHERNET -> RouteType.LAN
                    else -> RouteType.WIFI
                }
            }
        } catch (_: Exception) {
            RouteType.WIFI
        }
    }

    fun stop() {
        refreshJob?.cancel()
        refreshJob = null
        periodicJob?.cancel()
        periodicJob = null
        stopNsd()
        _isScanning.value = false
    }

    private fun stopNsd() {
        nsdSource?.stop()
        nsdSource = null
    }

    fun release() {
        stop()
        scope.cancel()
    }

    companion object {
        const val SCANNING_MESSAGE = "สแกน AppleCast Diana...."
        private const val PERIODIC_REFRESH_MS = 10_000L
        private const val STALE_TIMEOUT_MS = 15_000L
    }
}
