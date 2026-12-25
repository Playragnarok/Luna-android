package com.limelight.applecast

import com.limelight.applecast.discovery.AppleCastEndpoint
import com.limelight.applecast.discovery.AppleCastHostAggregator
import com.limelight.applecast.discovery.RouteType
import com.limelight.applecast.stream.AppleCastFrameAssembler
import com.limelight.applecast.stream.AppleCastProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AppleCastCoreTest {

    private fun makeVideoHeader(
        magic: Int = 0xAC01,
        codec: Int = 0x01,
        flags: Int = 0,
        frameId: Long,
        chunkIndex: Int,
        chunkCount: Int,
        timestampUs: Long
    ): ByteArray {
        return ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN).apply {
            putShort(magic.toShort())
            put(codec.toByte())
            put(flags.toByte())
            putInt(frameId.toInt())
            putShort(chunkIndex.toShort())
            putShort(chunkCount.toShort())
            putLong(timestampUs)
        }.array()
    }

    @Test
    fun parseVideoHeader_validBigEndian() {
        val raw = makeVideoHeader(
            magic = 0xAC01,
            codec = AppleCastProtocol.CODEC_HEVC,
            flags = AppleCastProtocol.FLAG_KEYFRAME or AppleCastProtocol.FLAG_LAST_CHUNK,
            frameId = 42L,
            chunkIndex = 1,
            chunkCount = 2,
            timestampUs = 123_456_789L
        )
        val parsed = AppleCastProtocol.parseVideoHeader(raw, raw.size)
        assertNotNull(parsed)
        assertEquals(0xAC01, parsed!!.magic)
        assertEquals(AppleCastProtocol.CODEC_HEVC, parsed.codec)
        assertTrue(parsed.isKeyframe)
        assertTrue(parsed.isLastChunk)
        assertEquals(42L, parsed.frameId)
        assertEquals(1, parsed.chunkIndex)
        assertEquals(2, parsed.chunkCount)
        assertEquals(123_456_789L, parsed.timestampUs)
    }

    @Test
    fun parseVideoHeader_rejectsBadMagicOrBounds() {
        val badMagic = makeVideoHeader(magic = 0xDEAD, frameId = 1, chunkIndex = 0, chunkCount = 1, timestampUs = 0)
        assertNull(AppleCastProtocol.parseVideoHeader(badMagic, badMagic.size))

        val badIndex = makeVideoHeader(frameId = 1, chunkIndex = 2, chunkCount = 2, timestampUs = 0)
        assertNull(AppleCastProtocol.parseVideoHeader(badIndex, badIndex.size))
    }

    @Test
    fun parseAudioHeader_validBigEndian() {
        val raw = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
            putShort(0xAC02.toShort())
            put(0x01.toByte())
            put(0x00.toByte())
            putInt(99)
            putLong(555_000L)
        }.array()
        val parsed = AppleCastProtocol.parseAudioHeader(raw, raw.size)
        assertNotNull(parsed)
        assertEquals(99L, parsed!!.seq)
        assertEquals(555_000L, parsed.timestampUs)
    }

    @Test
    fun frameAssembler_reassemblesOutOfOrderAndIgnoresDuplicates() {
        val completed = mutableListOf<Pair<Long, ByteArray>>()
        var lossCalls = 0
        val assembler = AppleCastFrameAssembler(
            maxFrameLag = 1,
            onFrameComplete = { f -> completed.add(f.frameId to f.data.copyOf(f.length)) },
            onFrameUnrecoverable = { lossCalls++ }
        )

        val h1 = AppleCastProtocol.VideoPacketHeader(0xAC01, 1, AppleCastProtocol.FLAG_KEYFRAME, 10, 1, 2, 1000)
        val h0 = AppleCastProtocol.VideoPacketHeader(0xAC01, 1, AppleCastProtocol.FLAG_KEYFRAME, 10, 0, 2, 1000)
        val p0 = byteArrayOf(0, 0, 0, 1, 0x40)
        val p1 = byteArrayOf(0x01, 0x02, 0x03)

        assembler.pushChunk(h1, p1, 0, p1.size)
        assembler.pushChunk(h1, p1, 0, p1.size) // duplicate
        assertEquals(0, completed.size)
        assertEquals(1L, assembler.duplicateChunks)

        assembler.pushChunk(h0, p0, 0, p0.size)
        assertEquals(1, completed.size)
        assertEquals(10L, completed[0].first)
        assertArrayEquals(p0 + p1, completed[0].second)
        assertEquals(0, lossCalls)
    }

    @Test
    fun frameAssembler_dropsStaleIncompleteFrameAndSignalsLoss() {
        val completed = mutableListOf<Long>()
        var totalDropped = 0
        val assembler = AppleCastFrameAssembler(
            maxFrameLag = 1,
            onFrameComplete = { f -> completed.add(f.frameId) },
            onFrameUnrecoverable = { dropped -> totalDropped += dropped }
        )

        val p = byteArrayOf(1, 2, 3, 4)
        // Frame 1 incomplete (chunk 0 of 2)
        assembler.pushChunk(
            AppleCastProtocol.VideoPacketHeader(0xAC01, 1, 0, 1, 0, 2, 100),
            p, 0, p.size
        )
        // Frame 2 arrives (still within lag=1)
        assembler.pushChunk(
            AppleCastProtocol.VideoPacketHeader(0xAC01, 1, 0, 2, 0, 2, 200),
            p, 0, p.size
        )
        assertEquals(0, totalDropped)

        // Frame 3 arrives -> frame 1 lag is 2 (> maxFrameLag=1), must be dropped!
        assembler.pushChunk(
            AppleCastProtocol.VideoPacketHeader(0xAC01, 1, 1, 3, 0, 1, 300),
            p, 0, p.size
        )
        assertEquals(listOf(3L), completed)
        assertEquals(2, totalDropped) // frame 1 evicted + frame 2 dropped when frame 3 completed
    }

    @Test
    fun hostAggregator_deduplicatesByUuidAndPicksLowestRtt() {
        val vpn = AppleCastEndpoint(
            hostId = "mac-uuid-1",
            name = "MacBook Pro",
            address = "100.80.1.10",
            routeType = RouteType.VPN,
            rttMs = 34,
            width = 1920, height = 1080, fps = 60, codec = "hevc",
            videoPort = 1998, audioPort = 1999, controlPort = 2000,
            hasAudio = true, activeClient = false, lastSeenEpochMs = 1000
        )
        val wifi = vpn.copy(address = "192.168.1.50", routeType = RouteType.WIFI, rttMs = 4, lastSeenEpochMs = 1001)
        val merged = AppleCastHostAggregator.mergeAndRank(listOf(vpn, wifi))

        assertEquals(1, merged.size)
        assertEquals("192.168.1.50", merged[0].address)
        assertEquals(RouteType.WIFI, merged[0].routeType)
        assertEquals(4L, merged[0].rttMs)
        assertEquals(1, merged[0].alternateRouteCount)
    }

    @Test
    fun classifyRoute_detectsCgnatAndTailscale() {
        assertEquals(RouteType.VPN, AppleCastHostAggregator.classifyRoute("100.64.10.2", RouteType.MANUAL))
        assertEquals(RouteType.VPN, AppleCastHostAggregator.classifyRoute("my-mac.ts.net", RouteType.MANUAL))
        assertEquals(RouteType.WIFI, AppleCastHostAggregator.classifyRoute("192.168.0.22", RouteType.MANUAL))
    }

    @Test
    fun sanitizeHostAddress_stripsSchemePortAndPath() {
        assertEquals(
            "192.168.1.50",
            com.limelight.applecast.data.AppleCastSettingsStore.sanitizeHostAddress("http://192.168.1.50:1997/applecast/info")
        )
        assertEquals(
            "my-mac.ts.net",
            com.limelight.applecast.data.AppleCastSettingsStore.sanitizeHostAddress("  https://my-mac.ts.net/  ")
        )
    }

    @Test
    fun vpnHelpers_normalizeNetBirdUrlAndStripCidr() {
        assertEquals(
            "https://netbird.example.com",
            com.limelight.applecast.discovery.VpnPeerSources.normalizeNetBirdBaseUrl("https://netbird.example.com/api/")
        )
        assertEquals(
            "https://netbird.example.com",
            com.limelight.applecast.discovery.VpnPeerSources.normalizeNetBirdBaseUrl("https://netbird.example.com/api/peers")
        )
        assertEquals(
            "100.64.0.10",
            com.limelight.applecast.discovery.AppleCastHttpProber.stripCidrPrefix("100.64.0.10/16")
        )
        assertEquals(
            "my-mac.ts.net",
            com.limelight.applecast.discovery.AppleCastHttpProber.stripCidrPrefix("my-mac.ts.net.")
        )
        assertTrue(com.limelight.applecast.discovery.SubnetScanner.isVpnInterfaceName("tun0"))
        assertTrue(com.limelight.applecast.discovery.SubnetScanner.isVpnInterfaceName("wg0"))
    }

    @Test
    fun subnetScanner_extractScanPrefixesFromVpn_filtersAndCaps() {
        val prefixes = com.limelight.applecast.discovery.SubnetScanner.extractScanPrefixesFromVpn(
            localIps = listOf("100.88.12.5"),
            routedSubnets = listOf(
                "0.0.0.0" to 0,          // skip default route
                "100.64.0.0" to 10,      // skip huge CGNAT route
                "100.90.5.0" to 24,      // skip CGNAT routed subnet
                "192.168.10.0" to 24,    // keep private LAN /24 route
                "10.0.5.0" to 24,        // keep private LAN /24 route
                "172.16.2.0" to 24       // capped by maxPrefixes = 3
            ),
            maxPrefixes = 3
        )
        assertEquals(listOf("100.88.12", "192.168.10", "10.0.5"), prefixes)
    }

    @Test
    fun frameAssembler_defaultLagToleratesBriefOutOfOrderWithoutSpuriousIdr() {
        val completed = mutableListOf<Long>()
        var lossCalls = 0
        val assembler = AppleCastFrameAssembler(
            onFrameComplete = { f -> completed.add(f.frameId) },
            onFrameUnrecoverable = { lossCalls++ }
        )
        val p = byteArrayOf(0, 0, 0, 1, 0x41)

        // Frame 10 starts (chunk 0 of 2)
        assembler.pushChunk(AppleCastProtocol.VideoPacketHeader(0xAC01, 1, 0, 10, 0, 2, 1000), p, 0, p.size)
        // Frame 11 and 12 partially arrive before frame 10's second chunk (lag = 2 <= default 3)
        assembler.pushChunk(AppleCastProtocol.VideoPacketHeader(0xAC01, 1, 0, 11, 0, 2, 1016), p, 0, p.size)
        assembler.pushChunk(AppleCastProtocol.VideoPacketHeader(0xAC01, 1, 0, 12, 0, 2, 1032), p, 0, p.size)
        // Frame 10 completes just in time -> no loss, no spurious IDR!
        assembler.pushChunk(AppleCastProtocol.VideoPacketHeader(0xAC01, 1, 0, 10, 1, 2, 1000), p, 0, p.size)

        assertEquals(listOf(10L), completed)
        assertEquals(0, lossCalls)
    }
}
