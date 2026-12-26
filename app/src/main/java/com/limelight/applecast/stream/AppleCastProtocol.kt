package com.limelight.applecast.stream

import com.google.gson.JsonObject
import java.util.Locale

/**
 * AppleCast Diana v1.1 (Sunshine-native RS-FEC) wire protocol constants,
 * Big-Endian header parsers, and JSON Lines control builders.
 */
object AppleCastProtocol {
    const val SERVICE_TYPE = "_applecast._tcp."
    const val INFO_PORT = 1997
    const val DEFAULT_VIDEO_PORT = 1997
    const val DEFAULT_AUDIO_PORT = 1998
    const val DEFAULT_CONTROL_PORT = 1999

    const val VIDEO_MAGIC = 0xAC01
    const val AUDIO_MAGIC = 0xAC02

    const val VIDEO_HEADER_SIZE = 20
    const val FEC_SUBHEADER_SIZE = 6
    const val MAX_VIDEO_PAYLOAD_BYTES = 1160
    const val MAX_FEC_UDP_PAYLOAD_SIZE = VIDEO_HEADER_SIZE + FEC_SUBHEADER_SIZE + MAX_VIDEO_PAYLOAD_BYTES // 1186
    const val MAX_UDP_PACKET_SIZE = 2048

    const val AUDIO_HEADER_SIZE = 16
    const val AUDIO_PAYLOAD_SIZE = 960 // Fixed 5.000ms (240 frames, 48kHz, 2ch, PCM S16LE)
    const val AUDIO_OPUS_FRAMES_PER_PACKET = 480 // 10.000ms (480 frames, 48kHz, 2ch, Opus)
    const val AUDIO_PACKET_INTERVAL_US = 5000L

    const val CODEC_HEVC = 0x01
    const val CODEC_H264 = 0x02
    const val AUDIO_CODEC_PCM_S16LE = 0x01
    const val AUDIO_CODEC_OPUS = 0x02

    const val AUDIO_FLAG_FEC_PARITY = 0x08
    const val AUDIO_FEC_DATA_SHARDS = 4
    const val AUDIO_FEC_PARITY_SHARDS = 2
    const val AUDIO_FEC_SUBHEADER_SIZE_PCM = 4
    const val AUDIO_FEC_SUBHEADER_SIZE_OPUS = 6

    const val AUDIO_SAMPLE_RATE = 48000
    const val AUDIO_CHANNELS = 2

    const val FLAG_KEYFRAME = 0x01
    const val FLAG_LAST_CHUNK = 0x02
    const val FLAG_EXTENDED_DISPLAY = 0x04
    const val FLAG_FEC_PARITY = 0x08

    const val DEFAULT_FEC_PERCENT = 20
    const val MAX_CONTROL_DATAGRAM_BYTES = 512

    val VIDEO_HOLE_PUNCH = byteArrayOf(0xAC.toByte(), 0x01, 0x00, 0x00)
    val AUDIO_HOLE_PUNCH = byteArrayOf(0xAC.toByte(), 0x02, 0x00, 0x00)

    data class VideoPacketHeader(
        val magic: Int,
        val codec: Int,
        val flags: Int,
        val frameId: Long,      // UInt32 stored in Long
        val chunkIndex: Int,    // UInt16 (data index 0..<totalDataChunks, or parity index 0..<m)
        val chunkCount: Int,    // UInt16 (always totalDataChunks of frame)
        val timestampUs: Long   // UInt64
    ) {
        val isKeyframe: Boolean get() = (flags and FLAG_KEYFRAME) != 0
        val isLastChunk: Boolean get() = (flags and FLAG_LAST_CHUNK) != 0
        val isExtendedDisplay: Boolean get() = (flags and FLAG_EXTENDED_DISPLAY) != 0
        val isFecParity: Boolean get() = (flags and FLAG_FEC_PARITY) != 0
    }

    data class FecSubheader(
        val blockIndex: Int,          // UInt8: 0..<blockCount
        val blockCount: Int,          // UInt8: 1..4
        val dataShardsInBlock: Int,   // UInt8: k (1..255)
        val parityShardsInBlock: Int, // UInt8: m (1..255)
        val lastChunkPayloadLen: Int  // UInt16 BE: 1..1160
    )

    data class AudioPacketHeader(
        val magic: Int,
        val codec: Int,
        val flags: Int,
        val seq: Long,          // UInt32 stored in Long (or groupStartSeq when isFecParity)
        val timestampUs: Long   // UInt64
    ) {
        val isFecParity: Boolean get() = (flags and AUDIO_FLAG_FEC_PARITY) != 0
    }

    data class AudioFecSubheader(
        val parityIndex: Int,
        val dataShards: Int,
        val parityShards: Int,
        val origCodec: Int,
        val opusShardLength: Int // 0 for PCM (fixed AUDIO_PAYLOAD_SIZE)
    )

    fun parseVideoHeader(buffer: ByteArray, length: Int): VideoPacketHeader? {
        if (length < VIDEO_HEADER_SIZE) return null
        val magic = readUInt16BE(buffer, 0)
        if (magic != VIDEO_MAGIC) return null

        val codec = buffer[2].toInt() and 0xFF
        val flags = buffer[3].toInt() and 0xFF
        val frameId = readUInt32BE(buffer, 4)
        val chunkIndex = readUInt16BE(buffer, 8)
        val chunkCount = readUInt16BE(buffer, 10)
        val timestampUs = readInt64BE(buffer, 12)

        if (chunkCount <= 0) return null
        val isParity = (flags and FLAG_FEC_PARITY) != 0
        // For data packets, chunkIndex must be in 0..<totalDataChunks.
        // For parity packets, chunkIndex is 0..<m (validated against subheader).
        if (!isParity && chunkIndex >= chunkCount) return null
        return VideoPacketHeader(magic, codec, flags, frameId, chunkIndex, chunkCount, timestampUs)
    }

    fun parseFecSubheader(buffer: ByteArray, length: Int, header: VideoPacketHeader): FecSubheader? {
        val minLen = VIDEO_HEADER_SIZE + FEC_SUBHEADER_SIZE + MAX_VIDEO_PAYLOAD_BYTES
        if (length < minLen) return null

        val blockIndex = buffer[20].toInt() and 0xFF
        val blockCount = buffer[21].toInt() and 0xFF
        val k = buffer[22].toInt() and 0xFF
        val m = buffer[23].toInt() and 0xFF
        val lastChunkPayloadLen = readUInt16BE(buffer, 24)

        if (blockCount !in 1..4) return null
        if (blockIndex !in 0 until blockCount) return null
        if (k !in 1..255 || m !in 1..255 || k + m > 255) return null
        if (header.chunkIndex !in 0 until m) return null
        if (lastChunkPayloadLen !in 1..MAX_VIDEO_PAYLOAD_BYTES) return null

        return FecSubheader(blockIndex, blockCount, k, m, lastChunkPayloadLen)
    }

    fun parseAudioHeader(buffer: ByteArray, length: Int): AudioPacketHeader? {
        if (length < AUDIO_HEADER_SIZE) return null
        val magic = readUInt16BE(buffer, 0)
        if (magic != AUDIO_MAGIC) return null

        val codec = buffer[2].toInt() and 0xFF
        if (codec != AUDIO_CODEC_PCM_S16LE && codec != AUDIO_CODEC_OPUS) return null

        val flags = buffer[3].toInt() and 0xFF
        val seq = readUInt32BE(buffer, 4)
        val timestampUs = readInt64BE(buffer, 8)
        return AudioPacketHeader(magic, codec, flags, seq, timestampUs)
    }

    fun parseAudioFecSubheader(buffer: ByteArray, length: Int, header: AudioPacketHeader): AudioFecSubheader? {
        if (!header.isFecParity) return null
        if (length < AUDIO_HEADER_SIZE + AUDIO_FEC_SUBHEADER_SIZE_PCM) return null

        val pIdx = buffer[AUDIO_HEADER_SIZE].toInt() and 0xFF
        val k = buffer[AUDIO_HEADER_SIZE + 1].toInt() and 0xFF
        val m = buffer[AUDIO_HEADER_SIZE + 2].toInt() and 0xFF
        val origCodec = buffer[AUDIO_HEADER_SIZE + 3].toInt() and 0xFF

        if (k !in 1..16 || m !in 1..8 || pIdx !in 0 until m || k + m > 255) return null
        if (origCodec == AUDIO_CODEC_PCM_S16LE) {
            if (length < AUDIO_HEADER_SIZE + AUDIO_FEC_SUBHEADER_SIZE_PCM + AUDIO_PAYLOAD_SIZE) return null
            return AudioFecSubheader(pIdx, k, m, origCodec, 0)
        } else if (origCodec == AUDIO_CODEC_OPUS) {
            if (length < AUDIO_HEADER_SIZE + AUDIO_FEC_SUBHEADER_SIZE_OPUS) return null
            val shardLen = readUInt16BE(buffer, AUDIO_HEADER_SIZE + 4)
            if (shardLen < 2 || shardLen > MAX_VIDEO_PAYLOAD_BYTES + 2) return null
            if (length < AUDIO_HEADER_SIZE + AUDIO_FEC_SUBHEADER_SIZE_OPUS + shardLen) return null
            return AudioFecSubheader(pIdx, k, m, origCodec, shardLen)
        }
        return null
    }

    fun buildHelloJson(
        sessionId: String,
        width: Int,
        height: Int,
        fps: Int,
        bitrateMbps: Int,
        codec: String,
        audio: Boolean,
        fec: Boolean = true,
        fecPercent: Int = DEFAULT_FEC_PERCENT,
        audioFec: Boolean = true,
        audioCodec: String = "pcm"
    ): String {
        return JsonObject().apply {
            addProperty("cmd", "HELLO")
            addProperty("sessionId", sessionId)
            addProperty("width", width)
            addProperty("height", height)
            addProperty("fps", fps)
            addProperty("bitrateMbps", bitrateMbps)
            addProperty("codec", codec)
            addProperty("audio", audio)
            addProperty("fec", fec)
            addProperty("fecPercent", fecPercent.coerceIn(0, 50))
            addProperty("audioFec", audioFec)
            addProperty("audioCodec", audioCodec)
        }.toString() + "\n"
    }

    fun buildKeepaliveJson(sessionId: String, epochMs: Long): String {
        return JsonObject().apply {
            addProperty("cmd", "KEEPALIVE")
            addProperty("sessionId", sessionId)
            addProperty("t", epochMs)
        }.toString() + "\n"
    }

    fun buildLossStatsJson(sessionId: String, lossPct: Double, droppedFrames: Long): String {
        val clampedLoss = lossPct.coerceIn(0.0, 100.0)
        val roundedLoss = String.format(Locale.US, "%.1f", clampedLoss).toDouble()
        return JsonObject().apply {
            addProperty("cmd", "LOSS_STATS")
            addProperty("sessionId", sessionId)
            addProperty("lossPct", roundedLoss)
            addProperty("droppedFrames", droppedFrames.coerceAtLeast(0L))
        }.toString() + "\n"
    }

    fun buildRequestIdrJson(sessionId: String): String {
        return JsonObject().apply {
            addProperty("cmd", "REQUEST_IDR")
            addProperty("sessionId", sessionId)
        }.toString() + "\n"
    }

    fun buildByeJson(sessionId: String): String {
        return JsonObject().apply {
            addProperty("cmd", "BYE")
            addProperty("sessionId", sessionId)
        }.toString() + "\n"
    }

    private fun readUInt16BE(b: ByteArray, offset: Int): Int {
        return ((b[offset].toInt() and 0xFF) shl 8) or (b[offset + 1].toInt() and 0xFF)
    }

    private fun readUInt32BE(b: ByteArray, offset: Int): Long {
        return ((b[offset].toLong() and 0xFFL) shl 24) or
            ((b[offset + 1].toLong() and 0xFFL) shl 16) or
            ((b[offset + 2].toLong() and 0xFFL) shl 8) or
            (b[offset + 3].toLong() and 0xFFL)
    }

    private fun readInt64BE(b: ByteArray, offset: Int): Long {
        var result = 0L
        for (i in 0 until 8) {
            result = (result shl 8) or (b[offset + i].toLong() and 0xFFL)
        }
        return result
    }
}
