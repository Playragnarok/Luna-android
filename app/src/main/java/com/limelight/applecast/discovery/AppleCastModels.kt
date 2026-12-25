package com.limelight.applecast.discovery

import com.google.gson.annotations.SerializedName

enum class RouteType(val badgeLabel: String) {
    LAN("LAN"),
    WIFI("Wi-Fi"),
    VPN("VPN"),
    MANUAL("Manual")
}

data class AppleCastInfoResponse(
    @SerializedName("version") val version: Int = 1,
    @SerializedName("id") val id: String = "",
    @SerializedName("name") val name: String = "AppleCast Mac",
    @SerializedName("width") val width: Int = 1920,
    @SerializedName("height") val height: Int = 1080,
    @SerializedName("fps") val fps: Int = 60,
    @SerializedName("mode") val mode: String = "artemis-udp",
    @SerializedName("videoPort") val videoPort: Int = 1997,
    @SerializedName("audioPort") val audioPort: Int = 1998,
    @SerializedName("controlPort") val controlPort: Int = 1999,
    @SerializedName("codec") val codec: String = "hevc",
    @SerializedName("hasAudio") val hasAudio: Boolean = true,
    @SerializedName("activeClient") val activeClient: Boolean = false
)

data class AppleCastEndpoint(
    val hostId: String,
    val name: String,
    val address: String,
    val routeType: RouteType,
    val rttMs: Long,
    val width: Int,
    val height: Int,
    val fps: Int,
    val codec: String,
    val videoPort: Int,
    val audioPort: Int,
    val controlPort: Int,
    val hasAudio: Boolean,
    val activeClient: Boolean,
    val lastSeenEpochMs: Long
)

data class AppleCastHost(
    val id: String,
    val name: String,
    val endpoints: List<AppleCastEndpoint>,
    val bestEndpoint: AppleCastEndpoint
) {
    val address: String get() = bestEndpoint.address
    val routeType: RouteType get() = bestEndpoint.routeType
    val rttMs: Long get() = bestEndpoint.rttMs
    val width: Int get() = bestEndpoint.width
    val height: Int get() = bestEndpoint.height
    val fps: Int get() = bestEndpoint.fps
    val codec: String get() = bestEndpoint.codec
    val videoPort: Int get() = bestEndpoint.videoPort
    val audioPort: Int get() = bestEndpoint.audioPort
    val controlPort: Int get() = bestEndpoint.controlPort
    val hasAudio: Boolean get() = bestEndpoint.hasAudio
    val activeClient: Boolean get() = bestEndpoint.activeClient

    val alternateRouteCount: Int get() = (endpoints.size - 1).coerceAtLeast(0)
}

/**
 * Pure deduplication & lowest-RTT route selection helper (unit-testable).
 */
object AppleCastHostAggregator {
    fun mergeAndRank(endpoints: Collection<AppleCastEndpoint>): List<AppleCastHost> {
        if (endpoints.isEmpty()) return emptyList()

        return endpoints
            .groupBy { it.hostId.ifBlank { it.address.lowercase() } }
            .mapNotNull { (id, group) ->
                val dedupedByAddr = group
                    .groupBy { it.address.lowercase() }
                    .map { (_, sameAddr) ->
                        // Keep the freshest measurement, preferring non-MANUAL route metadata when equal
                        sameAddr.maxByOrNull { it.lastSeenEpochMs } ?: sameAddr.first()
                    }
                    .sortedWith(
                        compareBy<AppleCastEndpoint>(
                            { it.rttMs },
                            { routePriority(it.routeType) }
                        )
                    )
                val best = dedupedByAddr.firstOrNull() ?: return@mapNotNull null
                AppleCastHost(
                    id = id,
                    name = best.name.ifBlank { best.address },
                    endpoints = dedupedByAddr,
                    bestEndpoint = best
                )
            }
            .sortedWith(
                compareBy<AppleCastHost>(
                    { it.activeClient },
                    { it.rttMs },
                    { it.name.lowercase() }
                )
            )
    }

    private fun routePriority(route: RouteType): Int = when (route) {
        RouteType.LAN -> 0
        RouteType.WIFI -> 1
        RouteType.VPN -> 2
        RouteType.MANUAL -> 3
    }

    /** Classify whether an IPv4 address belongs to CGNAT / Tailscale / NetBird (100.64.0.0/10) or local LAN. */
    fun classifyRoute(address: String, hint: RouteType): RouteType {
        if (hint == RouteType.VPN || hint == RouteType.LAN || hint == RouteType.WIFI) {
            return hint
        }
        val lower = address.lowercase()
        if (lower.endsWith(".ts.net") || lower.endsWith(".netbird.cloud") || isCgnatIpv4(address)) {
            return RouteType.VPN
        }
        if (isPrivateLanIpv4(address)) {
            return RouteType.WIFI
        }
        return hint
    }

    fun isCgnatIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return a == 100 && b in 64..127
    }

    fun isPrivateLanIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }
}
