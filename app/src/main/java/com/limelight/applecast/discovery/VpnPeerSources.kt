package com.limelight.applecast.discovery

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import com.limelight.LimeLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class TailscaleDevicesResponse(
    @SerializedName("devices") val devices: List<TailscaleDevice>? = null
)

data class TailscaleDevice(
    @SerializedName("name") val name: String? = null,
    @SerializedName("hostname") val hostname: String? = null,
    @SerializedName("addresses") val addresses: List<String>? = null,
    @SerializedName("connectedToControl") val connectedToControl: Boolean? = null,
    @SerializedName("os") val os: String? = null
)

data class NetBirdPeer(
    @SerializedName("name") val name: String? = null,
    @SerializedName("ip") val ip: String? = null,
    @SerializedName("ipv6") val ipv6: String? = null,
    @SerializedName("connected") val connected: Boolean? = null,
    @SerializedName("dns_label") val dnsLabel: String? = null
)

data class VpnPeerResult(
    val provider: String,
    val targets: List<String>,
    val peerCount: Int = 0,
    val error: String? = null
)

/**
 * Layer 2 VPN peer discovery via Tailscale & NetBird APIs.
 * Only returns online peers (never sweeps 100.64.0.0/10) and reports actionable errors.
 */
class VpnPeerSources(
    private val gson: Gson = Gson()
) {
    private val apiClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    suspend fun fetchTailscaleOnlinePeers(tailnet: String, apiKey: String): VpnPeerResult =
        withContext(Dispatchers.IO) {
            val key = apiKey.trim()
            if (key.isEmpty()) return@withContext VpnPeerResult("Tailscale", emptyList())

            val tn = tailnet.trim().ifEmpty { "-" }
            val encodedTailnet = URLEncoder.encode(tn, "UTF-8")
            val url = "https://api.tailscale.com/api/v2/tailnet/$encodedTailnet/devices?fields=all"

            val request = Request.Builder()
                .url(url)
                .get()
                .header("Authorization", "Bearer $key")
                .header("Accept", "application/json")
                .build()

            try {
                apiClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val err = "Tailscale HTTP ${response.code}"
                        LimeLog.warning("Tailscale API returned HTTP ${response.code}")
                        return@withContext VpnPeerResult("Tailscale", emptyList(), error = err)
                    }
                    val body = response.body?.string()
                        ?: return@withContext VpnPeerResult("Tailscale", emptyList(), error = "Tailscale empty response")
                    val parsed = gson.fromJson(body, TailscaleDevicesResponse::class.java)
                    val devices = parsed?.devices ?: return@withContext VpnPeerResult("Tailscale", emptyList(), peerCount = 0)
                    val online = devices.filter { it.connectedToControl != false }

                    val targets = online
                        .flatMap { device ->
                            val cleaned = device.addresses.orEmpty()
                                .map { AppleCastHttpProber.stripCidrPrefix(it) }
                                .filter { it.isNotEmpty() }
                            val ipv4 = cleaned.filter { !it.contains(':') }
                            val ipv6 = cleaned.filter { it.contains(':') }
                            val dns = device.name?.let { AppleCastHttpProber.stripCidrPrefix(it) }
                                ?.takeIf { it.isNotEmpty() }
                            buildList {
                                addAll(ipv4)
                                addAll(ipv6)
                                if (ipv4.isEmpty() && ipv6.isEmpty() && dns != null) {
                                    add(dns)
                                }
                            }
                        }
                        .distinct()

                    VpnPeerResult("Tailscale", targets, peerCount = online.size)
                }
            } catch (e: Exception) {
                val msg = e.message?.take(60) ?: e.javaClass.simpleName
                LimeLog.warning("Tailscale API error: ${e.message}")
                VpnPeerResult("Tailscale", emptyList(), error = "Tailscale error: $msg")
            }
        }

    suspend fun fetchNetBirdOnlinePeers(baseUrl: String, token: String): VpnPeerResult =
        withContext(Dispatchers.IO) {
            val tok = token.trim()
            if (tok.isEmpty()) return@withContext VpnPeerResult("NetBird", emptyList())

            val base = normalizeNetBirdBaseUrl(baseUrl)
            val url = "$base/api/peers"

            val first = executeNetBirdRequest(url, "Token $tok")
            // Some self-hosted / IdP setups expect Bearer tokens instead of Token scheme
            val attempt = if (first.httpCode == 401) {
                executeNetBirdRequest(url, "Bearer $tok")
            } else {
                first
            }

            if (attempt.error != null) {
                return@withContext VpnPeerResult("NetBird", emptyList(), error = attempt.error)
            }

            val body = attempt.body ?: return@withContext VpnPeerResult("NetBird", emptyList(), error = "NetBird empty response")
            try {
                val type = object : TypeToken<List<NetBirdPeer>>() {}.type
                val peers = gson.fromJson<List<NetBirdPeer>>(body, type)
                    ?: return@withContext VpnPeerResult("NetBird", emptyList(), peerCount = 0)
                val online = peers.filter { it.connected != false }

                val targets = online
                    .flatMap { peer ->
                        val ip = peer.ip?.let { AppleCastHttpProber.stripCidrPrefix(it) }?.takeIf { it.isNotEmpty() }
                        val ipv6 = peer.ipv6?.let { AppleCastHttpProber.stripCidrPrefix(it) }?.takeIf { it.isNotEmpty() }
                        val dns = peer.dnsLabel?.let { AppleCastHttpProber.stripCidrPrefix(it) }?.takeIf { it.isNotEmpty() }
                        buildList {
                            if (ip != null) add(ip)
                            if (ipv6 != null) add(ipv6)
                            if (ip == null && ipv6 == null && dns != null) add(dns)
                        }
                    }
                    .distinct()

                VpnPeerResult("NetBird", targets, peerCount = online.size)
            } catch (e: Exception) {
                val msg = e.message?.take(60) ?: e.javaClass.simpleName
                LimeLog.warning("NetBird JSON parse error: ${e.message}")
                VpnPeerResult("NetBird", emptyList(), error = "NetBird parse error: $msg")
            }
        }

    private data class RawHttpResult(
        val httpCode: Int = 0,
        val body: String? = null,
        val error: String? = null
    )

    private fun executeNetBirdRequest(url: String, authHeader: String): RawHttpResult {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", authHeader)
            .header("Accept", "application/json")
            .build()

        return try {
            apiClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    LimeLog.warning("NetBird API returned HTTP ${response.code} for $url")
                    RawHttpResult(httpCode = response.code, error = "NetBird HTTP ${response.code}")
                } else {
                    RawHttpResult(httpCode = response.code, body = response.body?.string())
                }
            }
        } catch (e: Exception) {
            val msg = e.message?.take(60) ?: e.javaClass.simpleName
            LimeLog.warning("NetBird API error: ${e.message}")
            RawHttpResult(error = "NetBird error: $msg")
        }
    }

    companion object {
        const val DEFAULT_NETBIRD_URL = "https://api.netbird.io"

        /**
         * Normalizes user-entered NetBird base URL so pasting `https://host/api` or
         * `https://host/api/peers` never produces `/api/api/peers`.
         */
        fun normalizeNetBirdBaseUrl(raw: String): String {
            var base = raw.trim().ifEmpty { DEFAULT_NETBIRD_URL }.trimEnd('/')
            val lower = base.lowercase()
            when {
                lower.endsWith("/api/peers") -> base = base.substring(0, base.length - "/api/peers".length)
                lower.endsWith("/api") -> base = base.substring(0, base.length - "/api".length)
            }
            return base.trimEnd('/').ifEmpty { DEFAULT_NETBIRD_URL }
        }
    }
}
