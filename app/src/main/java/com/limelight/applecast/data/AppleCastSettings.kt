package com.limelight.applecast.data

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

enum class ResolutionPreset(val label: String) {
    DEVICE("ตามหน้าจอเครื่อง"),
    RES_1080P("1080p (1920x1080)"),
    RES_1440P("1440p (2560x1440)"),
    NATIVE_MAC("Native Mac")
}

enum class DisplayScaleMode(val label: String) {
    FIT("Fit"),
    FILL("Fill"),
    STRETCH("Stretch")
}

enum class OrientationLock(val label: String) {
    AUTO("Auto"),
    LANDSCAPE("Landscape"),
    PORTRAIT("Portrait")
}

enum class VideoCodecOption(val wireName: String, val label: String) {
    HEVC("hevc", "HEVC (H.265)"),
    H264("h264", "H.264 (AVC)")
}

data class AppleCastSettings(
    // Display
    val resolutionPreset: ResolutionPreset = ResolutionPreset.DEVICE,
    val scaleMode: DisplayScaleMode = DisplayScaleMode.FIT,
    val orientationLock: OrientationLock = OrientationLock.LANDSCAPE,
    val keepScreenOn: Boolean = true,

    // Stream & Decode
    val targetFps: Int = 60,
    val bitrateMbps: Int = 15,
    val codec: VideoCodecOption = VideoCodecOption.HEVC,
    val lowLatencyDecoder: Boolean = true,

    // Audio
    val enableAudio: Boolean = true,
    val useOpusAudio: Boolean = false,

    // Network & Discovery
    val autoConnect: Boolean = false,
    val enableMdns: Boolean = true,
    val enableSubnetFallback: Boolean = false,
    val enableVpnSubnetFallback: Boolean = true,
    val tailscaleTailnet: String = "-",
    val tailscaleApiKey: String = "",
    val netbirdBaseUrl: String = DEFAULT_NETBIRD_URL,
    val netbirdToken: String = "",
    val manualHosts: List<String> = emptyList(),

    // Diagnostics
    val showStatsOverlay: Boolean = false,

    // Last connected host (for Auto-Connect & API-key-free VPN reconnect)
    val lastHostId: String = "",
    val lastHostAddress: String = "",
    val recentHosts: List<String> = emptyList()
) {
    companion object {
        const val DEFAULT_NETBIRD_URL = "https://api.netbird.io"
        val SUPPORTED_FPS_OPTIONS = listOf(30, 60, 90, 120)
    }
}

class AppleCastSettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val securePrefs = SecurePrefs(context)
    private val gson = Gson()

    fun load(): AppleCastSettings {
        val manualJson = prefs.getString(KEY_MANUAL_HOSTS, null)
        val manualHosts: List<String> = if (manualJson.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching {
                val type = object : TypeToken<List<String>>() {}.type
                gson.fromJson<List<String>>(manualJson, type)
            }.getOrDefault(emptyList())
        }

        val recentJson = prefs.getString(KEY_RECENT_HOSTS, null)
        val recentHosts: List<String> = if (recentJson.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching {
                val type = object : TypeToken<List<String>>() {}.type
                gson.fromJson<List<String>>(recentJson, type)
            }.getOrDefault(emptyList())
        }

        return AppleCastSettings(
            resolutionPreset = enumValueOfOrDefault(
                prefs.getString(KEY_RESOLUTION, null),
                ResolutionPreset.DEVICE
            ),
            scaleMode = enumValueOfOrDefault(
                prefs.getString(KEY_SCALE_MODE, null),
                DisplayScaleMode.FIT
            ),
            orientationLock = enumValueOfOrDefault(
                prefs.getString(KEY_ORIENTATION, null),
                OrientationLock.LANDSCAPE
            ),
            keepScreenOn = prefs.getBoolean(KEY_KEEP_SCREEN_ON, true),
            targetFps = prefs.getInt(KEY_FPS, 60).coerceIn(30, 120),
            bitrateMbps = prefs.getInt(KEY_BITRATE_MBPS, 15).coerceIn(5, 100),
            codec = enumValueOfOrDefault(
                prefs.getString(KEY_CODEC, null),
                VideoCodecOption.HEVC
            ),
            lowLatencyDecoder = prefs.getBoolean(KEY_LOW_LATENCY, true),
            enableAudio = prefs.getBoolean(KEY_ENABLE_AUDIO, true),
            useOpusAudio = prefs.getBoolean(KEY_USE_OPUS_AUDIO, false),
            autoConnect = prefs.getBoolean(KEY_AUTO_CONNECT, false),
            enableMdns = prefs.getBoolean(KEY_ENABLE_MDNS, true),
            enableSubnetFallback = prefs.getBoolean(KEY_ENABLE_SUBNET, false),
            enableVpnSubnetFallback = prefs.getBoolean(KEY_ENABLE_VPN_SUBNET, true),
            tailscaleTailnet = prefs.getString(KEY_TAILSCALE_TAILNET, "-") ?: "-",
            tailscaleApiKey = securePrefs.getSecret(SEC_TAILSCALE_API_KEY),
            netbirdBaseUrl = prefs.getString(KEY_NETBIRD_URL, AppleCastSettings.DEFAULT_NETBIRD_URL)
                ?.takeIf { it.isNotBlank() } ?: AppleCastSettings.DEFAULT_NETBIRD_URL,
            netbirdToken = securePrefs.getSecret(SEC_NETBIRD_TOKEN),
            manualHosts = manualHosts.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            showStatsOverlay = prefs.getBoolean(KEY_STATS_OVERLAY, false),
            lastHostId = prefs.getString(KEY_LAST_HOST_ID, "") ?: "",
            lastHostAddress = prefs.getString(KEY_LAST_HOST_ADDRESS, "") ?: "",
            recentHosts = recentHosts.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_RECENT_HOSTS)
        )
    }

    fun save(settings: AppleCastSettings): Boolean {
        val cleanedManual = settings.manualHosts.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        prefs.edit()
            .putString(KEY_RESOLUTION, settings.resolutionPreset.name)
            .putString(KEY_SCALE_MODE, settings.scaleMode.name)
            .putString(KEY_ORIENTATION, settings.orientationLock.name)
            .putBoolean(KEY_KEEP_SCREEN_ON, settings.keepScreenOn)
            .putInt(KEY_FPS, settings.targetFps.coerceIn(30, 120))
            .putInt(KEY_BITRATE_MBPS, settings.bitrateMbps.coerceIn(5, 100))
            .putString(KEY_CODEC, settings.codec.name)
            .putBoolean(KEY_LOW_LATENCY, settings.lowLatencyDecoder)
            .putBoolean(KEY_ENABLE_AUDIO, settings.enableAudio)
            .putBoolean(KEY_USE_OPUS_AUDIO, settings.useOpusAudio)
            .putBoolean(KEY_AUTO_CONNECT, settings.autoConnect)
            .putBoolean(KEY_ENABLE_MDNS, settings.enableMdns)
            .putBoolean(KEY_ENABLE_SUBNET, settings.enableSubnetFallback)
            .putBoolean(KEY_ENABLE_VPN_SUBNET, settings.enableVpnSubnetFallback)
            .putString(KEY_TAILSCALE_TAILNET, settings.tailscaleTailnet.trim().ifEmpty { "-" })
            .putString(
                KEY_NETBIRD_URL,
                settings.netbirdBaseUrl.trim().ifEmpty { AppleCastSettings.DEFAULT_NETBIRD_URL }.trimEnd('/')
            )
            .putString(KEY_MANUAL_HOSTS, gson.toJson(cleanedManual))
            .putBoolean(KEY_STATS_OVERLAY, settings.showStatsOverlay)
            .putString(KEY_LAST_HOST_ID, settings.lastHostId)
            .putString(KEY_LAST_HOST_ADDRESS, settings.lastHostAddress)
            .putString(KEY_RECENT_HOSTS, gson.toJson(settings.recentHosts.distinct().take(MAX_RECENT_HOSTS)))
            .apply()

        val tsOk = securePrefs.putSecret(SEC_TAILSCALE_API_KEY, settings.tailscaleApiKey.trim())
        val nbOk = securePrefs.putSecret(SEC_NETBIRD_TOKEN, settings.netbirdToken.trim())
        return tsOk && nbOk
    }

    fun addManualHost(rawAddress: String): String? {
        val cleaned = sanitizeHostAddress(rawAddress)
        if (cleaned.isEmpty()) return null
        val current = load()
        if (current.manualHosts.any { it.equals(cleaned, ignoreCase = true) }) return null
        save(current.copy(manualHosts = current.manualHosts + cleaned))
        return cleaned
    }

    fun updateManualHost(oldAddress: String, rawNewAddress: String): String? {
        val cleaned = sanitizeHostAddress(rawNewAddress)
        if (cleaned.isEmpty()) return null
        val current = load()
        val index = current.manualHosts.indexOfFirst { it.equals(oldAddress, ignoreCase = true) }
        if (index < 0) return null
        val duplicate = current.manualHosts.withIndex().any { (i, existing) ->
            i != index && existing.equals(cleaned, ignoreCase = true)
        }
        if (duplicate) return null
        val updatedList = current.manualHosts.toMutableList().apply { this[index] = cleaned }
        save(current.copy(manualHosts = updatedList))
        return cleaned
    }

    fun removeManualHost(address: String) {
        val current = load()
        save(current.copy(manualHosts = current.manualHosts.filterNot { it.equals(address, ignoreCase = true) }))
    }

    fun recordLastConnected(hostId: String, hostAddress: String) {
        val cleaned = hostAddress.trim()
        val updatedRecent = if (cleaned.isNotEmpty()) {
            val current = load().recentHosts
            (listOf(cleaned) + current.filterNot { it.equals(cleaned, ignoreCase = true) }).take(MAX_RECENT_HOSTS)
        } else {
            load().recentHosts
        }
        prefs.edit()
            .putString(KEY_LAST_HOST_ID, hostId)
            .putString(KEY_LAST_HOST_ADDRESS, cleaned)
            .putString(KEY_RECENT_HOSTS, gson.toJson(updatedRecent))
            .apply()
    }

    fun clearRememberedHosts() {
        prefs.edit()
            .remove(KEY_LAST_HOST_ID)
            .remove(KEY_LAST_HOST_ADDRESS)
            .remove(KEY_RECENT_HOSTS)
            .apply()
    }

    fun updateScaleMode(mode: DisplayScaleMode) {
        prefs.edit().putString(KEY_SCALE_MODE, mode.name).apply()
    }

    fun updateShowStatsOverlay(show: Boolean) {
        prefs.edit().putBoolean(KEY_STATS_OVERLAY, show).apply()
    }

    private inline fun <reified T : Enum<T>> enumValueOfOrDefault(name: String?, default: T): T {
        if (name.isNullOrBlank()) return default
        return runCatching { enumValueOf<T>(name) }.getOrDefault(default)
    }

    companion object {
        fun sanitizeHostAddress(raw: String): String {
            var s = raw.trim()
            if (s.startsWith("http://", ignoreCase = true)) {
                s = s.substring(7)
            } else if (s.startsWith("https://", ignoreCase = true)) {
                s = s.substring(8)
            }
            val slashIdx = s.indexOf('/')
            if (slashIdx >= 0) {
                s = s.substring(0, slashIdx)
            }
            // Strip port if user pasted host:1997 (ignore bare IPv6 literals with multiple colons)
            val colonIdx = s.lastIndexOf(':')
            if (colonIdx > 0 && s.indexOf(':') == colonIdx) {
                val portPart = s.substring(colonIdx + 1)
                if (portPart.all { it.isDigit() }) {
                    s = s.substring(0, colonIdx)
                }
            }
            return s.trim()
        }

        private const val PREFS_NAME = "applecast_settings"
        private const val KEY_RESOLUTION = "resolution_preset"
        private const val KEY_SCALE_MODE = "scale_mode"
        private const val KEY_ORIENTATION = "orientation_lock"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        private const val KEY_FPS = "target_fps"
        private const val KEY_BITRATE_MBPS = "bitrate_mbps"
        private const val KEY_CODEC = "video_codec"
        private const val KEY_LOW_LATENCY = "low_latency_decoder"
        private const val KEY_ENABLE_AUDIO = "enable_audio"
        private const val KEY_USE_OPUS_AUDIO = "use_opus_audio"
        private const val KEY_AUTO_CONNECT = "auto_connect"
        private const val KEY_ENABLE_MDNS = "enable_mdns"
        private const val KEY_ENABLE_SUBNET = "enable_subnet_fallback"
        private const val KEY_ENABLE_VPN_SUBNET = "enable_vpn_subnet_fallback"
        private const val KEY_TAILSCALE_TAILNET = "tailscale_tailnet"
        private const val KEY_NETBIRD_URL = "netbird_base_url"
        private const val KEY_MANUAL_HOSTS = "manual_hosts"
        private const val KEY_STATS_OVERLAY = "stats_overlay"
        private const val KEY_LAST_HOST_ID = "last_host_id"
        private const val KEY_LAST_HOST_ADDRESS = "last_host_address"
        private const val KEY_RECENT_HOSTS = "recent_hosts"
        private const val MAX_RECENT_HOSTS = 10

        private const val SEC_TAILSCALE_API_KEY = "tailscale_api_key"
        private const val SEC_NETBIRD_TOKEN = "netbird_token"
    }
}
