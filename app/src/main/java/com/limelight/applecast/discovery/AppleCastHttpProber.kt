package com.limelight.applecast.discovery

import com.google.gson.Gson
import com.limelight.applecast.stream.AppleCastProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Probes GET http://<ip>:1997/applecast/info with route-appropriate timeouts:
 * ~250ms on LAN/Wi-Fi, ~2000ms (+1 retry for cold WireGuard/DERP handshakes) on VPN/Manual,
 * and ~700ms (no retry) for bounded VPN /24 sweeps.
 */
class AppleCastHttpProber(
    private val gson: Gson = Gson()
) {
    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .build()

    private val lanClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(LAN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(LAN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(LAN_TIMEOUT_MS + 100L, TimeUnit.MILLISECONDS)
        .build()

    private val vpnSweepClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(VPN_SWEEP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(VPN_SWEEP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(VPN_SWEEP_TIMEOUT_MS + 200L, TimeUnit.MILLISECONDS)
        .build()

    private val vpnClient: OkHttpClient = baseClient.newBuilder()
        .retryOnConnectionFailure(true)
        .connectTimeout(VPN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(VPN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(VPN_TIMEOUT_MS + 800L, TimeUnit.MILLISECONDS)
        .build()

    suspend fun probe(
        address: String,
        port: Int = AppleCastProtocol.INFO_PORT,
        routeHint: RouteType,
        isVpnOrManual: Boolean = (routeHint == RouteType.VPN || routeHint == RouteType.MANUAL),
        isSweep: Boolean = false
    ): AppleCastEndpoint? = withContext(Dispatchers.IO) {
        val cleanedHost = stripCidrPrefix(address)
        if (cleanedHost.isEmpty()) return@withContext null

        val hostForUrl = if (cleanedHost.contains(':') && !cleanedHost.startsWith("[")) {
            "[$cleanedHost]"
        } else {
            cleanedHost
        }

        val url = "http://$hostForUrl:$port/applecast/info"
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .build()

        val client = when {
            isSweep && isVpnOrManual -> vpnSweepClient
            isVpnOrManual -> vpnClient
            else -> lanClient
        }
        val maxAttempts = if (isVpnOrManual && !isSweep) 2 else 1

        for (attempt in 1..maxAttempts) {
            val startNs = System.nanoTime()
            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    val body = response.body?.string() ?: return@withContext null
                    val info = gson.fromJson(body, AppleCastInfoResponse::class.java) ?: return@withContext null
                    if (info.id.isBlank() && info.name.isBlank()) return@withContext null

                    val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                    val resolvedRoute = AppleCastHostAggregator.classifyRoute(cleanedHost, routeHint)

                    return@withContext AppleCastEndpoint(
                        hostId = info.id.ifBlank { cleanedHost.lowercase() },
                        name = info.name.ifBlank { cleanedHost },
                        address = cleanedHost,
                        routeType = resolvedRoute,
                        rttMs = rttMs,
                        width = info.width.takeIf { it > 0 } ?: 1920,
                        height = info.height.takeIf { it > 0 } ?: 1080,
                        fps = info.fps.takeIf { it > 0 } ?: 60,
                        codec = info.codec.ifBlank { "hevc" }.lowercase(),
                        videoPort = info.videoPort.takeIf { it > 0 } ?: AppleCastProtocol.DEFAULT_VIDEO_PORT,
                        audioPort = info.audioPort.takeIf { it > 0 } ?: AppleCastProtocol.DEFAULT_AUDIO_PORT,
                        controlPort = info.controlPort.takeIf { it > 0 } ?: AppleCastProtocol.DEFAULT_CONTROL_PORT,
                        hasAudio = info.hasAudio,
                        activeClient = info.activeClient,
                        lastSeenEpochMs = System.currentTimeMillis()
                    )
                }
            } catch (_: IOException) {
                if (attempt < maxAttempts) {
                    delay(VPN_RETRY_DELAY_MS)
                }
            } catch (_: Exception) {
                return@withContext null
            }
        }
        null
    }

    companion object {
        const val LAN_TIMEOUT_MS = 250L
        const val VPN_SWEEP_TIMEOUT_MS = 700L
        const val VPN_TIMEOUT_MS = 2000L
        private const val VPN_RETRY_DELAY_MS = 150L

        fun stripCidrPrefix(raw: String): String {
            val trimmed = raw.trim().trimEnd('.')
            val slash = trimmed.indexOf('/')
            return if (slash > 0) trimmed.substring(0, slash).trim() else trimmed
        }
    }
}
