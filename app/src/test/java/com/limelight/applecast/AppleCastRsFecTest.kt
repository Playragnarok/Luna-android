package com.limelight.applecast

import com.limelight.applecast.stream.AppleCastCauchyRs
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
import kotlin.random.Random

class AppleCastRsFecTest {

    private val shardSize = AppleCastProtocol.MAX_VIDEO_PAYLOAD_BYTES // 1160

    private fun makeRandomBytes(size: Int, seed: Int): ByteArray {
        val rng = Random(seed)
        return ByteArray(size) { rng.nextInt(0, 256).toByte() }
    }

    private fun splitFrame(frame: ByteArray): Array<ByteArray> {
        val count = (frame.size + shardSize - 1) / shardSize
        return Array(count) { i ->
            val start = i * shardSize
            val end = minOf(start + shardSize, frame.size)
            frame.copyOfRange(start, end)
        }
    }

    private fun makeDataHeader(
        frameId: Long,
        chunkIndex: Int,
        chunkCount: Int,
        isKeyframe: Boolean,
        timestampUs: Long = 10_000L
    ): AppleCastProtocol.VideoPacketHeader {
        var flags = 0
        if (isKeyframe) flags = flags or AppleCastProtocol.FLAG_KEYFRAME
        if (chunkIndex == chunkCount - 1) flags = flags or AppleCastProtocol.FLAG_LAST_CHUNK
        return AppleCastProtocol.VideoPacketHeader(
            magic = AppleCastProtocol.VIDEO_MAGIC,
            codec = AppleCastProtocol.CODEC_HEVC,
            flags = flags,
            frameId = frameId,
            chunkIndex = chunkIndex,
            chunkCount = chunkCount,
            timestampUs = timestampUs
        )
    }

    private fun makeParityDatagram(
        frameId: Long,
        isKeyframe: Boolean,
        totalDataChunks: Int,
        blockIndex: Int,
        blockCount: Int,
        k: Int,
        m: Int,
        parityIndex: Int,
        lastChunkPayloadLen: Int,
        parityPayload: ByteArray,
        timestampUs: Long = 10_000L
    ): ByteArray {
        val flags = (if (isKeyframe) AppleCastProtocol.FLAG_KEYFRAME else 0) or AppleCastProtocol.FLAG_FEC_PARITY
        return ByteBuffer.allocate(AppleCastProtocol.VIDEO_HEADER_SIZE + AppleCastProtocol.FEC_SUBHEADER_SIZE + shardSize)
            .order(ByteOrder.BIG_ENDIAN)
            .apply {
                putShort(AppleCastProtocol.VIDEO_MAGIC.toShort())
                put(AppleCastProtocol.CODEC_HEVC.toByte())
                put(flags.toByte())
                putInt(frameId.toInt())
                putShort(parityIndex.toShort())
                putShort(totalDataChunks.toShort())
                putLong(timestampUs)
                // 6-byte FEC subheader
                put(blockIndex.toByte())
                put(blockCount.toByte())
                put(k.toByte())
                put(m.toByte())
                putShort(lastChunkPayloadLen.toShort())
                // 1160-byte parity shard
                put(parityPayload, 0, shardSize)
            }.array()
    }

    @Test
    fun cauchyRs_smallSingleBlockPFrame_recoversErasedTruncatedLastChunk() {
        // 4 full chunks + 1 short tail chunk (317 bytes) -> 5 data chunks in 1 block
        val frameLen = 4 * shardSize + 317
        val frame = makeRandomBytes(frameLen, seed = 42)
        val dataChunks = splitFrame(frame)
        val m = 2
        val parity = AppleCastCauchyRs.encodeParity(dataChunks, m, shardSize)

        // Erase chunk 1 (full 1160B) AND chunk 4 (truncated 317B tail!)
        val rxData = Array<ByteArray?>(dataChunks.size) { i ->
            if (i == 1 || i == 4) null else dataChunks[i]
        }
        val rxLens = IntArray(dataChunks.size) { i -> dataChunks[i].size }
        val rxParity = Array<ByteArray?>(m) { p -> parity[p] }

        val recovered = AppleCastCauchyRs.recoverBlock(
            k = dataChunks.size,
            m = m,
            dataShards = rxData,
            dataLengths = rxLens,
            parityShards = rxParity,
            shardSize = shardSize
        )
        assertNotNull(recovered)
        assertEquals(2, recovered!!.size)
        assertArrayEquals(dataChunks[1], recovered[1])
        // Tail chunk trimmed back to exact 317 bytes matches original byte-for-byte
        assertArrayEquals(dataChunks[4], recovered[4]!!.copyOf(317))
    }

    @Test
    fun cauchyRs_multiBlockLargeKeyframe_recoversMaxMErasuresPerBlock() {
        for (blockCount in 2..4) {
            // Large keyframe (~42 KB..85 KB) with non-multiple-of-1160 tail
            val totalChunks = blockCount * 11 + 3
            val tailLen = 529
            val frameLen = (totalChunks - 1) * shardSize + tailLen
            val frame = makeRandomBytes(frameLen, seed = 100 + blockCount)
            val allChunks = splitFrame(frame)
            val reconstructed = ByteArray(frameLen)

            for (b in 0 until blockCount) {
                val slice = AppleCastCauchyRs.blockSlice(totalChunks, blockCount, b)
                val blockData = Array(slice.k) { c -> allChunks[slice.dataStart + c] }
                val m = maxOf(2, (slice.k * 20 + 99) / 100) // ~20% FEC
                val parity = AppleCastCauchyRs.encodeParity(blockData, m, shardSize)

                // Erase EXACTLY m data shards (including last chunk in the final block!)
                val erasedLocal = LinkedHashSet<Int>()
                erasedLocal.add(0)
                if (b == blockCount - 1) {
                    erasedLocal.add(slice.k - 1) // truncated tail chunk!
                }
                var idx = 1
                while (erasedLocal.size < m && idx < slice.k) {
                    erasedLocal.add(idx)
                    idx += 2
                }

                val rxData = Array<ByteArray?>(slice.k) { c -> if (c in erasedLocal) null else blockData[c] }
                val rxLens = IntArray(slice.k) { c -> blockData[c].size }
                val rxParity = Array<ByteArray?>(m) { p -> parity[p] }

                val recovered = AppleCastCauchyRs.recoverBlock(slice.k, m, rxData, rxLens, rxParity, shardSize)
                assertNotNull("blockCount=$blockCount block=$b must recover", recovered)

                for (c in 0 until slice.k) {
                    val g = slice.dataStart + c
                    val expectedLen = if (g == totalChunks - 1) tailLen else shardSize
                    val bytes = rxData[c] ?: recovered!![c]!!
                    System.arraycopy(bytes, 0, reconstructed, g * shardSize, expectedLen)
                }
            }

            assertArrayEquals("blockCount=$blockCount full keyframe mismatch", frame, reconstructed)
        }
    }

    @Test
    fun assembler_fecRecoversInterleavedKeyframeWithoutIdrAndReportsLossStats() {
        val completed = mutableListOf<ByteArray>()
        var unrecoverableCalls = 0
        val assembler = AppleCastFrameAssembler(
            maxFrameLag = 3,
            fecEnabled = true,
            onFrameComplete = { f -> completed.add(f.data.copyOf(f.length)) },
            onFrameUnrecoverable = { unrecoverableCalls++ }
        )

        // 2-block keyframe, 10 data chunks, tail = 411 bytes
        val tailLen = 411
        val totalChunks = 10
        val frame = makeRandomBytes((totalChunks - 1) * shardSize + tailLen, seed = 777)
        val chunks = splitFrame(frame)
        val blockCount = 2
        val m = 2

        for (b in 0 until blockCount) {
            val slice = AppleCastCauchyRs.blockSlice(totalChunks, blockCount, b)
            val blockData = Array(slice.k) { c -> chunks[slice.dataStart + c] }
            val parity = AppleCastCauchyRs.encodeParity(blockData, m, shardSize)

            // Drop 1 data chunk in block 0 (chunk 1) and the truncated LAST chunk in block 1 (chunk 9)
            for (c in 0 until slice.k) {
                val g = slice.dataStart + c
                if (g == 1 || g == 9) continue
                val hdr = makeDataHeader(frameId = 5, chunkIndex = g, chunkCount = totalChunks, isKeyframe = true)
                assembler.pushChunk(hdr, chunks[g], 0, chunks[g].size)
            }
            // Send only 1 parity shard (out-of-order: parity[1]) — enough to recover 1 erasure!
            val pDatagram = makeParityDatagram(
                frameId = 5,
                isKeyframe = true,
                totalDataChunks = totalChunks,
                blockIndex = b,
                blockCount = blockCount,
                k = slice.k,
                m = m,
                parityIndex = 1,
                lastChunkPayloadLen = tailLen,
                parityPayload = parity[1]
            )
            val pHdr = AppleCastProtocol.parseVideoHeader(pDatagram, pDatagram.size)!!
            assembler.pushParityPacket(pHdr, pDatagram, 0, pDatagram.size)
        }

        assertEquals(0, unrecoverableCalls)
        assertEquals(1, completed.size)
        assertArrayEquals(frame, completed[0])
        assertEquals(2L, assembler.fecRecoveredPacketsTotal)

        val stats = assembler.drainLossStatsSnapshot()
        assertEquals(0L, stats.droppedFrames)
        assertEquals(2L, stats.missingBeforeFec)
        assertEquals(10L, stats.expectedPackets)
        assertEquals(20.0, stats.lossPct, 0.01)
    }

    @Test
    fun assembler_unrecoverableBlockTriggersCallbackAfterDeadline() {
        val completed = mutableListOf<Long>()
        var unrecoverableCount = 0
        val assembler = AppleCastFrameAssembler(
            maxFrameLag = 1,
            fecEnabled = true,
            onFrameComplete = { f -> completed.add(f.frameId) },
            onFrameUnrecoverable = { dropped -> unrecoverableCount += dropped }
        )

        // Frame 1 has 4 chunks, we drop 2 chunks and send only 1 parity (unrecoverable)
        val frame = makeRandomBytes(3 * shardSize + 200, seed = 99)
        val chunks = splitFrame(frame)
        val parity = AppleCastCauchyRs.encodeParity(chunks, m = 2, shardSize = shardSize)

        // Deliver chunks 0 and 1 (drop 2 and 3)
        assembler.pushChunk(makeDataHeader(1, 0, 4, true), chunks[0], 0, chunks[0].size)
        assembler.pushChunk(makeDataHeader(1, 1, 4, true), chunks[1], 0, chunks[1].size)
        val pDatagram = makeParityDatagram(1, true, 4, 0, 1, 4, 2, 0, 200, parity[0])
        val pHdr = AppleCastProtocol.parseVideoHeader(pDatagram, pDatagram.size)!!
        assembler.pushParityPacket(pHdr, pDatagram, 0, pDatagram.size)

        // While waiting for parity, NO premature IDR callback!
        assertEquals(0, unrecoverableCount)

        // Frame 2 arrives completely -> frame 1 evicted unrecovered -> triggers IDR callback once
        val small = byteArrayOf(0, 0, 0, 1, 0x41)
        assembler.pushChunk(makeDataHeader(2, 0, 1, false), small, 0, small.size)

        assertEquals(1, unrecoverableCount)
        assertEquals(listOf(2L), completed)
        val stats = assembler.drainLossStatsSnapshot()
        assertEquals(1L, stats.droppedFrames)
        assertTrue(stats.lossPct > 0.0)
    }

    @Test
    fun assembler_nonFecHostBackwardCompatible() {
        val completed = mutableListOf<ByteArray>()
        var unrecoverable = 0
        val assembler = AppleCastFrameAssembler(
            maxFrameLag = 3,
            fecEnabled = false,
            onFrameComplete = { f -> completed.add(f.data.copyOf(f.length)) },
            onFrameUnrecoverable = { unrecoverable++ }
        )

        val p0 = byteArrayOf(0, 0, 0, 1, 0x40, 0x01)
        val p1 = byteArrayOf(0x02, 0x03, 0x04)
        assembler.pushChunk(makeDataHeader(1, 0, 2, true), p0, 0, p0.size)
        assembler.pushChunk(makeDataHeader(1, 1, 2, true), p1, 0, p1.size)

        assertEquals(0, unrecoverable)
        assertEquals(1, completed.size)
        assertArrayEquals(p0 + p1, completed[0])
    }

    @Test
    fun protocol_defaultsAndControlJsonAndSubheader() {
        assertEquals(1997, AppleCastProtocol.INFO_PORT)
        assertEquals(1997, AppleCastProtocol.DEFAULT_VIDEO_PORT)
        assertEquals(1998, AppleCastProtocol.DEFAULT_AUDIO_PORT)
        assertEquals(1999, AppleCastProtocol.DEFAULT_CONTROL_PORT)

        val hello = AppleCastProtocol.buildHelloJson(
            sessionId = "sid-1",
            width = 1920,
            height = 1080,
            fps = 90,
            bitrateMbps = 15,
            codec = "hevc",
            audio = true,
            fec = true,
            fecPercent = 20
        )
        assertTrue(hello.contains("\"fec\":true"))
        assertTrue(hello.contains("\"fecPercent\":20"))
        assertTrue(hello.endsWith("\n"))

        val lossJson = AppleCastProtocol.buildLossStatsJson("sid-1", 1.234, 2)
        assertTrue(lossJson.contains("\"cmd\":\"LOSS_STATS\""))
        assertTrue(lossJson.contains("\"lossPct\":1.2"))
        assertTrue(lossJson.contains("\"droppedFrames\":2"))
        assertTrue(lossJson.endsWith("\n"))

        val badSub = makeParityDatagram(1, true, 4, 0, 1, 4, 2, 0, 0, ByteArray(shardSize))
        val badHdr = AppleCastProtocol.parseVideoHeader(badSub, badSub.size)!!
        assertNull(AppleCastProtocol.parseFecSubheader(badSub, badSub.size, badHdr))
    }
}
