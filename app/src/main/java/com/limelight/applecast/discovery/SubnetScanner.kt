package com.limelight.applecast.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.limelight.applecast.stream.AppleCastProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Snapshot of active VPN network metadata retrieved purely via documented Android APIs
 * (ConnectivityManager.allNetworks + LinkProperties + NetworkInterface) — no API key or root required.
 */
data class VpnNetworkInfo(
    val localIps: List<String>,
    val routedSubnets: List<Pair<String, Int>>, // (ip, prefixLength)
    val searchDomains: List<String>,
    val interfaceNames: List<String>
) {
    val isActive: Boolean get() = localIps.isNotEmpty() || interfaceNames.isNotEmpty()
}

/**
 * Fallback /24 subnet scanner for:
 * - Wi-Fi / LAN when AP Isolation or multicast blocking breaks mDNS.
 * - Active VPN /24 around the device's own tunnel IP plus explicitly routed private /24 subnets
 *   (strictly capped, never sweeps 100.64.0.0/10 or 0.0.0.0/0).
 */
class SubnetScanner(
    private val prober: AppleCastHttpProber,
    private val maxConcurrency: Int = 28
) {
    suspend fun scanCurrentSubnet(
        routeHint: RouteType = RouteType.WIFI,
        onFound: (AppleCastEndpoint) -> Unit
    ): List<AppleCastEndpoint> = withContext(Dispatchers.IO) {
        val localIps = findLocalLanIpv4Addresses()
        val prefixes = localIps.mapNotNull { ipv4Prefix24(it) }.distinct()
        scanPrefixes(
            prefixes = prefixes,
            excludeIps = localIps.toSet(),
            routeHint = routeHint,
            isVpnOrManual = false,
            onFound = onFound
        )
    }

    suspend fun scanCurrentVpnSubnet(
        context: Context? = null,
        onFound: (AppleCastEndpoint) -> Unit
    ): List<AppleCastEndpoint> = withContext(Dispatchers.IO) {
        val vpnInfo = if (context != null) {
            inspectActiveVpnNetworks(context)
        } else {
            VpnNetworkInfo(
                localIps = findLocalVpnIpv4Addresses(),
                routedSubnets = emptyList(),
                searchDomains = emptyList(),
                interfaceNames = emptyList()
            )
        }
        val prefixes = extractScanPrefixesFromVpn(
            localIps = vpnInfo.localIps,
            routedSubnets = vpnInfo.routedSubnets
        )
        scanPrefixes(
            prefixes = prefixes,
            excludeIps = vpnInfo.localIps.toSet(),
            routeHint = RouteType.VPN,
            isVpnOrManual = true,
            onFound = onFound
        )
    }

    private suspend fun scanPrefixes(
        prefixes: List<String>,
        excludeIps: Set<String>,
        routeHint: RouteType,
        isVpnOrManual: Boolean,
        onFound: (AppleCastEndpoint) -> Unit
    ): List<AppleCastEndpoint> {
        if (prefixes.isEmpty()) return emptyList()

        val targets = buildList {
            for (prefix in prefixes) {
                for (host in 1..254) {
                    val candidate = "$prefix.$host"
                    if (candidate !in excludeIps) add(candidate)
                }
            }
        }

        val semaphore = Semaphore(maxConcurrency)
        return coroutineScope {
            targets.map { ip ->
                async {
                    semaphore.withPermit {
                        val endpoint = prober.probe(
                            address = ip,
                            port = AppleCastProtocol.INFO_PORT,
                            routeHint = routeHint,
                            isVpnOrManual = isVpnOrManual,
                            isSweep = isVpnOrManual
                        )
                        if (endpoint != null) {
                            onFound(endpoint)
                        }
                        endpoint
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    private fun findLocalLanIpv4Addresses(): List<String> {
        val result = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase()
                if (isVpnInterfaceName(name) || name.startsWith("rmnet")) {
                    continue
                }
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (AppleCastHostAggregator.isPrivateLanIpv4(ip) && !AppleCastHostAggregator.isCgnatIpv4(ip)) {
                            result.add(ip)
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return result.distinct()
    }

    companion object {
        private const val MAX_VPN_SCAN_PREFIXES = 3

        fun isVpnInterfaceName(name: String): Boolean {
            val lower = name.lowercase()
            return lower.startsWith("tun") ||
                lower.startsWith("utun") ||
                lower.startsWith("wg") ||
                lower.startsWith("ppp") ||
                lower.startsWith("zt")
        }

        /**
         * Reads active VPN IPv4 addresses, advertised private routes, and DNS search domains
         * via ConnectivityManager.allNetworks + LinkProperties (handles split-tunnel VPNs on API 21+).
         */
        @Suppress("DEPRECATION")
        fun inspectActiveVpnNetworks(context: Context): VpnNetworkInfo {
            val localIps = linkedSetOf<String>()
            val routedSubnets = linkedSetOf<Pair<String, Int>>()
            val searchDomains = linkedSetOf<String>()
            val ifaceNames = linkedSetOf<String>()

            try {
                val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (cm != null) {
                    for (network in cm.allNetworks) {
                        val caps = cm.getNetworkCapabilities(network) ?: continue
                        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                        val lp = cm.getLinkProperties(network) ?: continue
                        lp.interfaceName?.takeIf { it.isNotBlank() }?.let { ifaceNames.add(it) }
                        lp.domains
                            ?.split(',', ' ')
                            ?.map { it.trim().trimEnd('.') }
                            ?.filter { it.isNotEmpty() }
                            ?.let { searchDomains.addAll(it) }

                        for (la in lp.linkAddresses) {
                            val addr = la.address
                            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                                addr.hostAddress?.let { localIps.add(it) }
                            }
                        }

                        for (route in lp.routes) {
                            val dest = route.destination
                            val addr = dest.address
                            if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isMulticastAddress) {
                                addr.hostAddress?.let { ip ->
                                    routedSubnets.add(ip to dest.prefixLength)
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {}

            // Fallback to enumerating NetworkInterface for VPN tunnels / CGNAT IPs
            for (ip in findLocalVpnIpv4Addresses()) {
                localIps.add(ip)
            }

            return VpnNetworkInfo(
                localIps = localIps.toList(),
                routedSubnets = routedSubnets.toList(),
                searchDomains = searchDomains.toList(),
                interfaceNames = ifaceNames.toList()
            )
        }

        /**
         * Pure helper: selects /24 prefixes around the device's own VPN IP and explicitly routed
         * private subnets (prefix >= 24), strictly skipping 0.0.0.0/0, 100.64.0.0/10, and capping total prefixes.
         */
        fun extractScanPrefixesFromVpn(
            localIps: List<String>,
            routedSubnets: List<Pair<String, Int>>,
            maxPrefixes: Int = MAX_VPN_SCAN_PREFIXES
        ): List<String> {
            val result = linkedSetOf<String>()

            // 1. /24 around device's own active VPN IP(s)
            for (ip in localIps) {
                if (AppleCastHostAggregator.isCgnatIpv4(ip) || AppleCastHostAggregator.isPrivateLanIpv4(ip)) {
                    ipv4Prefix24(ip)?.let { result.add(it) }
                }
                if (result.size >= maxPrefixes) return result.toList()
            }

            // 2. Explicitly routed private LAN /24 (or narrower) subnets advertised by the VPN
            for ((ip, prefixLen) in routedSubnets) {
                if (prefixLen < 24 || prefixLen > 32) continue
                if (AppleCastHostAggregator.isCgnatIpv4(ip)) continue
                if (!AppleCastHostAggregator.isPrivateLanIpv4(ip)) continue
                ipv4Prefix24(ip)?.let { result.add(it) }
                if (result.size >= maxPrefixes) return result.toList()
            }

            return result.toList()
        }

        private fun ipv4Prefix24(ip: String): String? {
            val parts = ip.split('.')
            if (parts.size != 4) return null
            if (parts.any { p -> p.toIntOrNull()?.let { it in 0..255 } != true }) return null
            return "${parts[0]}.${parts[1]}.${parts[2]}"
        }

        fun findLocalVpnIpv4Addresses(): List<String> {
            val result = mutableListOf<String>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                for (iface in interfaces) {
                    if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                    val isVpnIface = isVpnInterfaceName(iface.name)
                    for (addr in iface.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (isVpnIface && (AppleCastHostAggregator.isCgnatIpv4(ip) || AppleCastHostAggregator.isPrivateLanIpv4(ip))) {
                                result.add(ip)
                            } else if (AppleCastHostAggregator.isCgnatIpv4(ip)) {
                                result.add(ip)
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
            return result.distinct()
        }
    }
}
