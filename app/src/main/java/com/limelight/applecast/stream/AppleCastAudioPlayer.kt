package com.limelight.applecast.stream

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import com.limelight.LimeLog
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Smooth low-latency UDP PCM S16LE receiver for AppleCast Diana v1.1:
 * - Header: 16 bytes (0xAC02, codec 0x01, flags 0x00, seq UInt32 BE, timestampUs +5000µs/packet)
 * - Payload: fixed 960 bytes (240 frames, 48kHz stereo, 5.000ms/packet from host pacer)
 * - Tiny sequence-ordered jitter buffer (prefill 3 packets = 15ms, cap 10 packets = 50ms)
 *   to absorb Wi-Fi/VPN micro-jitter and prevent AudioTrack underruns.
 */
class AppleCastAudioPlayer(
    private val hostAddress: InetAddress,
    private val audioPort: Int,
    initialMuted: Boolean,
    private val onRxBytes: (Int) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(initialMuted)
    private var thread: Thread? = null
    private var socket: DatagramSocket? = null
    private var audioTrack: AudioTrack? = null

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
        if (isMuted) {
            runCatching { audioTrack?.flush() }
        }
    }

    fun isMuted(): Boolean = muted.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return

        thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var track: AudioTrack? = null
            var udp: DatagramSocket? = null
            val jitterBuffer = TreeMap<Long, ByteArray>()
            var hasNextSeq = false
            var nextSeq = 0L
            var prebuffering = true

            try {
                udp = DatagramSocket().apply {
                    receiveBufferSize = 256 * 1024
                    soTimeout = 20
                }
                socket = udp

                // Hole-punch from the exact socket receiving audio
                val punch = DatagramPacket(
                    AppleCastProtocol.AUDIO_HOLE_PUNCH,
                    AppleCastProtocol.AUDIO_HOLE_PUNCH.size,
                    hostAddress,
                    audioPort
                )
                repeat(3) {
                    runCatching { udp.send(punch) }
                    if (it < 2) Thread.sleep(15)
                }

                track = createLowLatencyTrack()
                audioTrack = track
                track?.play()

                val recvBuf = ByteArray(AppleCastProtocol.MAX_UDP_PACKET_SIZE)
                val packet = DatagramPacket(recvBuf, recvBuf.size)

                while (running.get()) {
                    var received = false
                    try {
                        udp.receive(packet)
                        received = true
                    } catch (_: SocketTimeoutException) {
                        // Fall through to drain/resync if needed
                    }

                    if (received) {
                        val len = packet.length
                        onRxBytes(len)
                        val header = AppleCastProtocol.parseAudioHeader(recvBuf, len)
                        if (header != null) {
                            val pcmLen = len - AppleCastProtocol.AUDIO_HEADER_SIZE
                            if (pcmLen > 0 && (pcmLen and 1) == 0) {
                                if (muted.get()) {
                                    jitterBuffer.clear()
                                    prebuffering = true
                                    hasNextSeq = false
                                } else {
                                    val seq = header.seq
                                    if (!hasNextSeq) {
                                        hasNextSeq = true
                                        nextSeq = seq
                                    }
                                    // Ignore duplicate/old packets behind playout cursor
                                    if (AppleCastFrameAssembler.compareUInt32(seq, nextSeq) >= 0) {
                                        if (!jitterBuffer.containsKey(seq)) {
                                            val pcmCopy = ByteArray(pcmLen)
                                            System.arraycopy(recvBuf, AppleCastProtocol.AUDIO_HEADER_SIZE, pcmCopy, 0, pcmLen)
                                            jitterBuffer[seq] = pcmCopy
                                        }
                                    }
                                    // Cap queue at 10 packets (~50ms) to avoid latency buildup
                                    while (jitterBuffer.size > MAX_JITTER_PACKETS) {
                                        val oldest = jitterBuffer.pollFirstEntry() ?: break
                                        nextSeq = oldest.key + 1L
                                    }
                                }
                            }
                        }
                    }

                    if (muted.get() || track == null || track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        continue
                    }

                    if (prebuffering) {
                        if (jitterBuffer.size < PREBUFFER_PACKETS) {
                            continue
                        }
                        prebuffering = false
                        // Start from oldest buffered sequence
                        jitterBuffer.firstKey()?.let { nextSeq = it }
                    }

                    // Drain in-order packets (and skip past a genuine gap if queue grows past threshold)
                    while (jitterBuffer.isNotEmpty()) {
                        val headKey = jitterBuffer.firstKey() ?: break
                        val isNext = AppleCastFrameAssembler.compareUInt32(headKey, nextSeq) <= 0
                        val gapTimedOut = jitterBuffer.size >= PREBUFFER_PACKETS + 2
                        if (!isNext && !gapTimedOut) break

                        val entry = jitterBuffer.pollFirstEntry() ?: break
                        nextSeq = (entry.key + 1L) and 0xFFFF_FFFFL
                        writePcm(track, entry.value)
                    }

                    if (jitterBuffer.isEmpty() && !received) {
                        // Enter short prebuffer only after an actual idle gap to avoid crackling
                        prebuffering = true
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    LimeLog.warning("Audio receiver stopped: ${e.message}")
                }
            } finally {
                jitterBuffer.clear()
                runCatching { track?.pause() }
                runCatching { track?.flush() }
                runCatching { track?.release() }
                audioTrack = null
                runCatching { udp?.close() }
                socket = null
            }
        }, "AppleCast - AudioUDP").apply { start() }
    }

    private fun writePcm(track: AudioTrack, pcm: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            track.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
        } else {
            track.write(pcm, 0, pcm.size)
        }
    }

    fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        thread?.interrupt()
        runCatching { thread?.join(500) }
        thread = null
    }

    private fun createLowLatencyTrack(): AudioTrack? {
        val sampleRate = AppleCastProtocol.AUDIO_SAMPLE_RATE
        val channelMask = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        // Ensure >= 40ms (8 × 960B = 7680B) buffer to absorb Wi-Fi/VPN bursts without AudioTrack underrun
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
            .coerceAtLeast(AppleCastProtocol.AUDIO_PAYLOAD_SIZE * 8)

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .apply {
                if (Build.VERSION.SDK_INT in Build.VERSION_CODES.N until Build.VERSION_CODES.O) {
                    @Suppress("DEPRECATION")
                    setFlags(AudioAttributes.FLAG_LOW_LATENCY)
                }
            }
            .build()

        val candidates = listOf(
            minBuf to true,
            (minBuf * 2) to true,
            (minBuf * 2) to false
        )
        for ((bufSize, lowLatency) in candidates) {
            try {
                val track = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(format)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setBufferSizeInBytes(bufSize)
                        .setPerformanceMode(
                            if (lowLatency) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                            else AudioTrack.PERFORMANCE_MODE_NONE
                        )
                        .build()
                } else {
                    AudioTrack(
                        attrs,
                        format,
                        bufSize,
                        AudioTrack.MODE_STREAM,
                        android.media.AudioManager.AUDIO_SESSION_ID_GENERATE
                    )
                }
                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    LimeLog.info("AudioTrack initialized: buf=$bufSize lowLatency=$lowLatency")
                    return track
                }
                track.release()
            } catch (e: Exception) {
                LimeLog.warning("AudioTrack init failed (buf=$bufSize lowLatency=$lowLatency): ${e.message}")
            }
        }
        return null
    }

    companion object {
        private const val PREBUFFER_PACKETS = 3   // 3 × 5ms = 15ms jitter cushion
        private const val MAX_JITTER_PACKETS = 10 // 10 × 5ms = 50ms hard cap
    }
}
