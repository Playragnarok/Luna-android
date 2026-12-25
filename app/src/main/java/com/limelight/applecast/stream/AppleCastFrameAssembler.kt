package com.limelight.applecast.stream

import java.util.ArrayDeque
import java.util.BitSet

/**
 * Reassembles fragmented AppleCast Diana v1.1 UDP video packets into Annex-B access units,
 * with bit-exact Sunshine Cauchy RS-FEC recovery when enabled via HELLO_ACK.fec == true.
 *
 * Key properties:
 * - Fast path (0ms overhead): emits immediately when all data chunks arrive before parity.
 * - Supports interleaved / out-of-order data and parity chunks across 1..4 balanced blocks.
 * - When FEC is active, NEVER reports packet loss on a single missing chunk; only calls
 *   onFrameUnrecoverable() if a frame truly cannot be recovered after parity/reassembly deadline.
 * - Tracks exact pre-FEC lossPct and unrecovered droppedFrames for periodic LOSS_STATS reporting.
 * - Backward compatible with non-FEC hosts (HELLO_ACK.fec == false or omitted).
 */
class AppleCastFrameAssembler(
    @Volatile var maxFrameLag: Int = DEFAULT_MAX_FRAME_LAG,
    @Volatile var fecEnabled: Boolean = false,
    private val onFrameComplete: (AssembledFrame) -> Unit,
    private val onFrameUnrecoverable: (droppedFrames: Int) -> Unit
) {
    class AssembledFrame(
        val frameId: Long,
        val codec: Int,
        val isKeyframe: Boolean,
        val isExtendedDisplay: Boolean,
        val timestampUs: Long,
        val data: ByteArray,
        val length: Int,
        val fecRecoveredCount: Int = 0
    )

    data class LossStatsSnapshot(
        val lossPct: Double,
        val droppedFrames: Long,
        val expectedPackets: Long,
        val missingBeforeFec: Long
    )

    private class BlockParitySlot {
        var k: Int = 0
        var m: Int = 0
        var shards: Array<ByteArray?> = emptyArray()
        var receivedCount: Int = 0

        fun ensureCapacity(kVal: Int, mVal: Int) {
            if (shards.isEmpty()) {
                k = kVal
                m = mVal
                shards = arrayOfNulls(mVal)
            }
        }
    }

    private class PendingFrame(
        val frameId: Long,
        val codec: Int,
        var isKeyframe: Boolean,
        var isExtendedDisplay: Boolean,
        val timestampUs: Long,
        val chunkCount: Int // always totalDataChunks
    ) {
        val chunks: Array<ByteArray?> = arrayOfNulls(chunkCount)
        val chunkLengths: IntArray = IntArray(chunkCount)
        val received = BitSet(chunkCount)
        var receivedCount: Int = 0         // includes RS-recovered data shards
        var originalDataReceived: Int = 0  // excludes RS-recovered data shards (for LOSS_STATS)
        var fecRecoveredCount: Int = 0
        var totalBytes: Int = 0

        // FEC metadata (populated when any parity packet of this frame arrives)
        var blockCount: Int = 0
        var lastChunkPayloadLen: Int = 0
        var blocks: Array<BlockParitySlot?> = emptyArray()

        fun ensureBlocks(count: Int) {
            if (blockCount == 0) {
                blockCount = count
                blocks = arrayOfNulls(count)
            }
        }
    }

    private val pending = LinkedHashMap<Long, PendingFrame>()
    private val chunkPool = ArrayDeque<ByteArray>(MAX_POOLED_CHUNKS)
    private var hasLatestFrame = false
    private var latestFrameId: Long = 0L
    private var hasLastCompleted = false
    private var lastCompletedFrameId: Long = 0L

    private var outputBuffer = ByteArray(256 * 1024)

    var framesCompleted: Long = 0L
        private set
    var framesDropped: Long = 0L
        private set
    var duplicateChunks: Long = 0L
        private set
    var fecRecoveredPacketsTotal: Long = 0L
        private set
    var fecRecoveredFramesTotal: Long = 0L
        private set

    // Windowed LOSS_STATS counters (accessed from VideoUDP, drained from ControlTX under lossLock)
    private val lossLock = Any()
    private var windowExpectedPackets: Long = 0L
    private var windowMissingBeforeFec: Long = 0L
    private var windowDroppedFrames: Long = 0L

    fun drainLossStatsSnapshot(): LossStatsSnapshot {
        synchronized(lossLock) {
            val expected = windowExpectedPackets
            val missing = windowMissingBeforeFec
            val dropped = windowDroppedFrames
            windowExpectedPackets = 0L
            windowMissingBeforeFec = 0L
            windowDroppedFrames = 0L
            val pct = if (expected > 0L) {
                ((missing.toDouble() / expected.toDouble()) * 100.0).coerceIn(0.0, 100.0)
            } else {
                0.0
            }
            return LossStatsSnapshot(
                lossPct = pct,
                droppedFrames = dropped,
                expectedPackets = expected,
                missingBeforeFec = missing
            )
        }
    }

    /** Push a video data packet (flags & 0x08 == 0). */
    fun pushChunk(
        header: AppleCastProtocol.VideoPacketHeader,
        payload: ByteArray,
        payloadOffset: Int,
        payloadLength: Int
    ) {
        if (header.isFecParity) {
            pushParityPacket(header, payload, 0, payloadOffset + payloadLength)
            return
        }
        if (payloadLength <= 0 || header.chunkCount <= 0 || header.chunkIndex !in 0 until header.chunkCount) {
            return
        }

        val frameId = header.frameId
        if (hasLastCompleted && compareUInt32(frameId, lastCompletedFrameId) <= 0) {
            return
        }

        if (!hasLatestFrame || compareUInt32(frameId, latestFrameId) > 0) {
            hasLatestFrame = true
            latestFrameId = frameId
            evictStaleFrames()
        } else if (diffUInt32(latestFrameId, frameId) > maxFrameLag) {
            return
        }

        val slot = pending[frameId] ?: PendingFrame(
            frameId = frameId,
            codec = header.codec,
            isKeyframe = header.isKeyframe,
            isExtendedDisplay = header.isExtendedDisplay,
            timestampUs = header.timestampUs,
            chunkCount = header.chunkCount
        ).also { pending[frameId] = it }

        if (slot.chunkCount != header.chunkCount) {
            evictSlotUnrecoverable(slot)
            pending.remove(frameId)
            onFrameUnrecoverable(1)
            return
        }

        if (slot.received.get(header.chunkIndex)) {
            duplicateChunks++
            return
        }

        if (header.isKeyframe) slot.isKeyframe = true
        if (header.isExtendedDisplay) slot.isExtendedDisplay = true

        val buf = acquireChunkBuffer(payloadLength)
        System.arraycopy(payload, payloadOffset, buf, 0, payloadLength)
        slot.chunks[header.chunkIndex] = buf
        slot.chunkLengths[header.chunkIndex] = payloadLength
        slot.received.set(header.chunkIndex)
        slot.receivedCount++
        slot.originalDataReceived++
        slot.totalBytes += payloadLength

        if (header.chunkIndex == slot.chunkCount - 1 && payloadLength in 1..AppleCastProtocol.MAX_VIDEO_PAYLOAD_BYTES) {
            slot.lastChunkPayloadLen = payloadLength
        }

        // Fast path: emit immediately with 0ms RS overhead when all data chunks arrived
        if (slot.receivedCount == slot.chunkCount) {
            emitFrame(slot)
            return
        }

        // If parity packets for this frame already arrived out-of-order, try recovery now
        if (fecEnabled && slot.blockCount > 0 && tryRecoverFrame(slot)) {
            emitFrame(slot)
        }
    }

    /** Push an FEC parity packet (flags & 0x08 != 0). `packetBuf` is the full UDP datagram starting at byte 0. */
    fun pushParityPacket(
        header: AppleCastProtocol.VideoPacketHeader,
        packetBuf: ByteArray,
        packetOffset: Int,
        packetLength: Int
    ) {
        if (!fecEnabled || !header.isFecParity) return
        val fullBuf = if (packetOffset == 0) packetBuf else packetBuf.copyOfRange(packetOffset, packetOffset + packetLength)
        val sub = AppleCastProtocol.parseFecSubheader(fullBuf, packetLength, header) ?: return

        val frameId = header.frameId
        if (hasLastCompleted && compareUInt32(frameId, lastCompletedFrameId) <= 0) {
            return
        }

        if (!hasLatestFrame || compareUInt32(frameId, latestFrameId) > 0) {
            hasLatestFrame = true
            latestFrameId = frameId
            evictStaleFrames()
        } else if (diffUInt32(latestFrameId, frameId) > maxFrameLag) {
            return
        }

        val slot = pending[frameId] ?: PendingFrame(
            frameId = frameId,
            codec = header.codec,
            isKeyframe = header.isKeyframe,
            isExtendedDisplay = header.isExtendedDisplay,
            timestampUs = header.timestampUs,
            chunkCount = header.chunkCount
        ).also { pending[frameId] = it }

        if (slot.chunkCount != header.chunkCount) {
            return
        }

        if (header.isKeyframe) slot.isKeyframe = true
        if (header.isExtendedDisplay) slot.isExtendedDisplay = true

        slot.ensureBlocks(sub.blockCount)
        if (slot.blockCount != sub.blockCount) return
        slot.lastChunkPayloadLen = sub.lastChunkPayloadLen

        val block = slot.blocks[sub.blockIndex] ?: BlockParitySlot().also {
            slot.blocks[sub.blockIndex] = it
        }
        block.ensureCapacity(sub.dataShardsInBlock, sub.parityShardsInBlock)
        if (block.k != sub.dataShardsInBlock || block.m != sub.parityShardsInBlock) return

        val pIdx = header.chunkIndex
        if (block.shards[pIdx] != null) {
            duplicateChunks++
            return
        }

        val shardSize = AppleCastProtocol.MAX_VIDEO_PAYLOAD_BYTES
        val parityBuf = acquireChunkBuffer(shardSize)
        System.arraycopy(
            fullBuf,
            AppleCastProtocol.VIDEO_HEADER_SIZE + AppleCastProtocol.FEC_SUBHEADER_SIZE,
            parityBuf,
            0,
            shardSize
        )
        block.shards[pIdx] = parityBuf
        block.receivedCount++

        if (tryRecoverFrame(slot)) {
            emitFrame(slot)
        }
    }

    /**
     * Attempts Cauchy RS recovery across all incomplete blocks of `slot`.
     * Returns true if ALL `slot.chunkCount` data chunks are now available (either received or recovered).
     */
    private fun tryRecoverFrame(slot: PendingFrame): Boolean {
        if (slot.receivedCount == slot.chunkCount) return true
        if (!fecEnabled || slot.blockCount <= 0) return false

        val shardSize = AppleCastProtocol.MAX_VIDEO_PAYLOAD_BYTES
        for (b in 0 until slot.blockCount) {
            val slice = AppleCastCauchyRs.blockSlice(slot.chunkCount, slot.blockCount, b)
            var missingInBlock = 0
            for (c in 0 until slice.k) {
                if (!slot.received.get(slice.dataStart + c)) {
                    missingInBlock++
                }
            }
            if (missingInBlock == 0) continue

            val block = slot.blocks[b] ?: continue
            if (block.k != slice.k || block.m <= 0) continue
            val presentData = slice.k - missingInBlock
            if (presentData + block.receivedCount < slice.k) continue

            // Build local views for this block
            val localData = arrayOfNulls<ByteArray>(slice.k)
            val localLens = IntArray(slice.k)
            for (c in 0 until slice.k) {
                val g = slice.dataStart + c
                localData[c] = slot.chunks[g]
                localLens[c] = slot.chunkLengths[g]
            }

            val recovered = AppleCastCauchyRs.recoverBlock(
                k = slice.k,
                m = block.m,
                dataShards = localData,
                dataLengths = localLens,
                parityShards = block.shards,
                shardSize = shardSize
            ) ?: continue

            for ((localIdx, data) in recovered) {
                val globalIdx = slice.dataStart + localIdx
                if (slot.received.get(globalIdx)) continue
                val actualLen = if (globalIdx == slot.chunkCount - 1 && slot.lastChunkPayloadLen in 1..shardSize) {
                    slot.lastChunkPayloadLen
                } else {
                    shardSize
                }
                slot.chunks[globalIdx] = data
                slot.chunkLengths[globalIdx] = actualLen
                slot.received.set(globalIdx)
                slot.receivedCount++
                slot.fecRecoveredCount++
                slot.totalBytes += actualLen
            }
        }

        return slot.receivedCount == slot.chunkCount
    }

    private fun emitFrame(slot: PendingFrame) {
        pending.remove(slot.frameId)

        // First try recovering any older pending frames that now have enough parity;
        // drop only those that genuinely cannot be recovered.
        var dropped = 0
        val olderReady = mutableListOf<PendingFrame>()
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (compareUInt32(entry.key, slot.frameId) < 0) {
                val oldSlot = entry.value
                if (fecEnabled && tryRecoverFrame(oldSlot)) {
                    it.remove()
                    olderReady.add(oldSlot)
                } else {
                    it.remove()
                    evictSlotUnrecoverable(oldSlot)
                    dropped++
                }
            }
        }

        // Emit any just-recovered older frames in frame order
        if (olderReady.isNotEmpty()) {
            olderReady.sortWith { a, b -> compareUInt32(a.frameId, b.frameId) }
            for (ready in olderReady) {
                deliverCompleteFrame(ready)
            }
        }

        if (dropped > 0) {
            onFrameUnrecoverable(dropped)
        }

        deliverCompleteFrame(slot)
    }

    private fun deliverCompleteFrame(slot: PendingFrame) {
        val lastIdx = slot.chunkCount - 1
        val tailLen = if (slot.lastChunkPayloadLen in 1..AppleCastProtocol.MAX_VIDEO_PAYLOAD_BYTES) {
            minOf(slot.chunkLengths[lastIdx], slot.lastChunkPayloadLen)
        } else {
            slot.chunkLengths[lastIdx]
        }

        var requiredBytes = 0
        for (i in 0 until slot.chunkCount) {
            requiredBytes += if (i == lastIdx) tailLen else slot.chunkLengths[i]
        }

        ensureOutputCapacity(requiredBytes)
        var pos = 0
        for (i in 0 until slot.chunkCount) {
            val chunk = slot.chunks[i] ?: continue
            val len = if (i == lastIdx) tailLen else slot.chunkLengths[i]
            System.arraycopy(chunk, 0, outputBuffer, pos, len)
            pos += len
        }

        val missingBeforeFec = (slot.chunkCount - slot.originalDataReceived).coerceAtLeast(0)
        synchronized(lossLock) {
            windowExpectedPackets += slot.chunkCount.toLong()
            windowMissingBeforeFec += missingBeforeFec.toLong()
        }

        if (slot.fecRecoveredCount > 0) {
            fecRecoveredPacketsTotal += slot.fecRecoveredCount.toLong()
            fecRecoveredFramesTotal++
        }

        val frameId = slot.frameId
        val codec = slot.codec
        val isKeyframe = slot.isKeyframe
        val isExt = slot.isExtendedDisplay
        val tsUs = slot.timestampUs
        val recCount = slot.fecRecoveredCount
        releaseSlotBuffers(slot)

        hasLastCompleted = true
        lastCompletedFrameId = frameId
        framesCompleted++

        onFrameComplete(
            AssembledFrame(
                frameId = frameId,
                codec = codec,
                isKeyframe = isKeyframe,
                isExtendedDisplay = isExt,
                timestampUs = tsUs,
                data = outputBuffer,
                length = pos,
                fecRecoveredCount = recCount
            )
        )
    }

    private fun evictStaleFrames() {
        var dropped = 0
        val recoveredReady = mutableListOf<PendingFrame>()
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val age = diffUInt32(latestFrameId, entry.key)
            if (age > maxFrameLag) {
                val slot = entry.value
                if (fecEnabled && tryRecoverFrame(slot)) {
                    it.remove()
                    recoveredReady.add(slot)
                } else {
                    it.remove()
                    evictSlotUnrecoverable(slot)
                    dropped++
                }
            }
        }
        if (recoveredReady.isNotEmpty()) {
            recoveredReady.sortWith { a, b -> compareUInt32(a.frameId, b.frameId) }
            for (ready in recoveredReady) {
                deliverCompleteFrame(ready)
            }
        }
        if (dropped > 0) {
            onFrameUnrecoverable(dropped)
        }
    }

    private fun evictSlotUnrecoverable(slot: PendingFrame) {
        val missing = (slot.chunkCount - slot.originalDataReceived).coerceAtLeast(0)
        synchronized(lossLock) {
            windowExpectedPackets += slot.chunkCount.toLong()
            windowMissingBeforeFec += missing.toLong()
            windowDroppedFrames += 1L
        }
        framesDropped++
        releaseSlotBuffers(slot)
    }

    private fun acquireChunkBuffer(minSize: Int): ByteArray {
        val candidate = chunkPool.pollFirst()
        if (candidate != null && candidate.size >= minSize) {
            return candidate
        }
        val allocSize = if (minSize <= AppleCastProtocol.MAX_UDP_PACKET_SIZE) {
            AppleCastProtocol.MAX_UDP_PACKET_SIZE
        } else {
            minSize
        }
        return ByteArray(allocSize)
    }

    private fun releaseSlotBuffers(slot: PendingFrame) {
        for (i in 0 until slot.chunkCount) {
            val buf = slot.chunks[i] ?: continue
            slot.chunks[i] = null
            if (chunkPool.size < MAX_POOLED_CHUNKS) {
                chunkPool.addFirst(buf)
            }
        }
        for (b in 0 until slot.blockCount) {
            val block = slot.blocks[b] ?: continue
            for (p in block.shards.indices) {
                val buf = block.shards[p] ?: continue
                block.shards[p] = null
                if (chunkPool.size < MAX_POOLED_CHUNKS) {
                    chunkPool.addFirst(buf)
                }
            }
            slot.blocks[b] = null
        }
    }

    private fun ensureOutputCapacity(required: Int) {
        if (outputBuffer.size < required) {
            var newSize = outputBuffer.size
            while (newSize < required) newSize *= 2
            outputBuffer = ByteArray(newSize)
        }
    }

    fun reset() {
        for (slot in pending.values) {
            releaseSlotBuffers(slot)
        }
        pending.clear()
        hasLatestFrame = false
        latestFrameId = 0L
        hasLastCompleted = false
        lastCompletedFrameId = 0L
        framesCompleted = 0L
        framesDropped = 0L
        duplicateChunks = 0L
        fecRecoveredPacketsTotal = 0L
        fecRecoveredFramesTotal = 0L
        synchronized(lossLock) {
            windowExpectedPackets = 0L
            windowMissingBeforeFec = 0L
            windowDroppedFrames = 0L
        }
    }

    companion object {
        const val DEFAULT_MAX_FRAME_LAG = 3
        const val VPN_MAX_FRAME_LAG = 5
        private const val MAX_POOLED_CHUNKS = 384

        /** Compare two UInt32 values stored in Long with wrap-around safety. */
        fun compareUInt32(a: Long, b: Long): Int {
            return (a.toInt() - b.toInt()).compareTo(0)
        }

        /** Signed distance a - b for UInt32 values stored in Long. */
        fun diffUInt32(a: Long, b: Long): Long {
            return (a.toInt() - b.toInt()).toLong()
        }
    }
}
