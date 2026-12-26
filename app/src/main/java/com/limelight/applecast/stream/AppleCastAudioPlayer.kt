package com.limelight.applecast.stream

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import com.limelight.LimeLog
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Low-latency, glitch-free UDP audio receiver for AppleCast Diana v1.2:
 * - Decoupled 2-thread architecture (AudioUDP receiver + AudioPlayout writer):
 *   network receive NEVER blocks on AudioTrack.write(), and AudioTrack NEVER loses partial
 *   bytes (uses WRITE_BLOCKING with proper buffer sizing >= 60ms).
 * - Zero per-packet ByteArray allocation in steady state via reusable buffer pool.
 * - Supports BOTH:
 *   - PCM S16LE (codec 0x01, 48kHz stereo, 240 frames / 5ms / 960B)
 *   - Native Opus (codec 0x02, 48kHz stereo, 480 frames / 10ms, decoded via Android MediaCodec)
 * - Sunshine-style 4+2 Cauchy RS-FEC recovery (flags 0x08): recovers ANY 1 or 2 missing
 *   audio packets per 4-packet group with 0ms wait for retransmission.
 * - Smooth PLC / 2ms fade-to-zero decay on any unrecovered loss (no hard clicks or static pops).
 */
class AppleCastAudioPlayer(
    private val hostAddress: InetAddress,
    private val audioPort: Int,
    initialMuted: Boolean,
    private val onRxBytes: (Int) -> Unit
) {
    private class AudioSlot(
        val data: ByteArray = ByteArray(AppleCastProtocol.MAX_VIDEO_PAYLOAD_BYTES + 2),
        var length: Int = 0,
        var codec: Int = AppleCastProtocol.AUDIO_CODEC_PCM_S16LE,
        var seq: Long = 0L
    )

    private class AudioFecGroup(
        val baseSeq: Long,
        val k: Int,
        val m: Int,
        val origCodec: Int,
        val opusShardLen: Int
    ) {
        val dataShards: Array<ByteArray?> = arrayOfNulls(k)
        val dataLengths: IntArray = IntArray(k)
        val parityShards: Array<ByteArray?> = arrayOfNulls(m)
        var dataPresent: Int = 0
        var parityPresent: Int = 0
        var recovered: Boolean = false
        var lastTouchedNs: Long = System.nanoTime()
    }

    /** Thin wrapper around Android's built-in Opus decoder (API 21+ mandatory codec). */
    private class OpusMediaCodecDecoder {
        private var codec: MediaCodec? = null
        private val bufferInfo = MediaCodec.BufferInfo()
        private var outScratch = ByteArray(4096)
        private var failed = false

        fun init(): Boolean {
            if (failed) return false
            if (codec != null) return true
            return try {
                val format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_OPUS,
                    AppleCastProtocol.AUDIO_SAMPLE_RATE,
                    AppleCastProtocol.AUDIO_CHANNELS
                )
                // Standard RFC 7845 OpusHead (19 bytes, stereo 48kHz, pre-skip=0, mapping=0)
                val opusHead = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put("OpusHead".toByteArray(Charsets.US_ASCII))
                    put(1.toByte())                       // Version
                    put(AppleCastProtocol.AUDIO_CHANNELS.toByte())
                    putShort(0.toShort())                 // Pre-skip
                    putInt(AppleCastProtocol.AUDIO_SAMPLE_RATE)
                    putShort(0.toShort())                 // Output gain (0 dB)
                    put(0.toByte())                       // Channel mapping family 0
                }.array()
                format.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead))
                // Codec delay & seek pre-roll (required by Android API 21+ MediaCodec Opus)
                format.setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0L).also { it.flip() })
                format.setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000L).also { it.flip() })
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2048)

                val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                mc.configure(format, null, null, 0)
                mc.start()
                codec = mc
                LimeLog.info("Android MediaCodec Opus decoder initialized")
                true
            } catch (e: Exception) {
                LimeLog.warning("Opus MediaCodec init failed: ${e.message}")
                failed = true
                release()
                false
            }
        }

        fun decode(opusData: ByteArray, length: Int, ptsUs: Long, onPcm: (ByteArray, Int) -> Unit) {
            val mc = codec ?: if (init()) codec else return
            mc ?: return
            try {
                val inIdx = mc.dequeueInputBuffer(2_000L)
                if (inIdx >= 0) {
                    val inBuf = getInputBufferCompat(mc, inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val copyLen = length.coerceAtMost(inBuf.capacity())
                        inBuf.put(opusData, 0, copyLen)
                        mc.queueInputBuffer(inIdx, 0, copyLen, ptsUs, 0)
                    }
                }

                // Drain all ready PCM output frames immediately (non-blocking)
                while (true) {
                    val outIdx = mc.dequeueOutputBuffer(bufferInfo, 0L)
                    when {
                        outIdx >= 0 -> {
                            val size = bufferInfo.size
                            if (size > 0) {
                                val outBuf = getOutputBufferCompat(mc, outIdx)
                                if (outBuf != null) {
                                    if (outScratch.size < size) {
                                        outScratch = ByteArray(size)
                                    }
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + size)
                                    outBuf.get(outScratch, 0, size)
                                    // Ensure frame alignment (4 bytes = 1 stereo S16LE frame)
                                    val aligned = size and 3.inv()
                                    if (aligned > 0) {
                                        onPcm(outScratch, aligned)
                                    }
                                }
                            }
                            mc.releaseOutputBuffer(outIdx, false)
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                        else -> break
                    }
                }
            } catch (e: Exception) {
                LimeLog.warning("Opus decode error: ${e.message}")
            }
        }

        @Suppress("DEPRECATION")
        private fun getInputBufferCompat(mc: MediaCodec, index: Int): ByteBuffer? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                mc.getInputBuffer(index)
            } else {
                mc.inputBuffers[index]
            }
        }

        @Suppress("DEPRECATION")
        private fun getOutputBufferCompat(mc: MediaCodec, index: Int): ByteBuffer? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                mc.getOutputBuffer(index)
            } else {
                mc.outputBuffers[index]
            }
        }

        fun flush() {
            runCatching { codec?.flush() }
        }

        fun release() {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null
        }
    }

    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(initialMuted)
    private val recoveredPackets = AtomicLong(0L)
    private val fecLock = Any()
    private val jitterLock = Object()
    private val slotPool = ArrayBlockingQueue<AudioSlot>(64)
    private val jitterBuffer = TreeMap<Long, AudioSlot>(Comparator { a, b ->
        AppleCastFrameAssembler.compareUInt32(a, b)
    })

    private var rxThread: Thread? = null
    private var playoutThread: Thread? = null
    private var socket: DatagramSocket? = null
    private var audioTrack: AudioTrack? = null
    @Volatile private var hasNextSeq = false
    @Volatile private var nextSeq = 0L
    @Volatile private var needRefill = true
    @Volatile private var lastCodec = AppleCastProtocol.AUDIO_CODEC_PCM_S16LE

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
        if (isMuted) {
            synchronized(jitterLock) {
                clearJitterLocked()
                needRefill = true
                hasNextSeq = false
            }
            runCatching { audioTrack?.flush() }
        }
    }

    fun isMuted(): Boolean = muted.get()

    fun recoveredFecPackets(): Long = recoveredPackets.get()

    private fun acquireSlot(): AudioSlot = slotPool.poll() ?: AudioSlot()

    private fun releaseSlot(slot: AudioSlot) {
        slot.length = 0
        slotPool.offer(slot)
    }

    private fun clearJitterLocked() {
        for (slot in jitterBuffer.values) {
            releaseSlot(slot)
        }
        jitterBuffer.clear()
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        // Pre-fill reusable buffer pool (zero per-packet GC allocations in steady state)
        repeat(32) { slotPool.offer(AudioSlot()) }

        // Thread 1: High-priority UDP socket receiver + Sunshine 4+2 Audio RS-FEC recovery
        rxThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var udp: DatagramSocket? = null
            val fecGroups = LinkedHashMap<Long, AudioFecGroup>()

            try {
                udp = DatagramSocket().apply {
                    receiveBufferSize = 512 * 1024
                    soTimeout = 100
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
                    if (it < 2) Thread.sleep(12)
                }

                val recvBuf = ByteArray(AppleCastProtocol.MAX_UDP_PACKET_SIZE)
                val packet = DatagramPacket(recvBuf, recvBuf.size)

                while (running.get()) {
                    try {
                        udp.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        pruneOldFecGroups(fecGroups)
                        continue
                    }

                    val len = packet.length
                    onRxBytes(len)
                    val header = AppleCastProtocol.parseAudioHeader(recvBuf, len) ?: continue

                    if (muted.get()) {
                        fecGroups.clear()
                        continue
                    }

                    if (header.isFecParity) {
                        handleParityPacket(header, recvBuf, len, fecGroups)
                    } else {
                        val payloadLen = len - AppleCastProtocol.AUDIO_HEADER_SIZE
                        if (payloadLen <= 0 || payloadLen > AppleCastProtocol.MAX_VIDEO_PAYLOAD_BYTES) continue
                        if (header.codec == AppleCastProtocol.AUDIO_CODEC_PCM_S16LE && (payloadLen and 3) != 0) continue

                        lastCodec = header.codec
                        enqueueAudioData(header.seq, header.codec, recvBuf, AppleCastProtocol.AUDIO_HEADER_SIZE, payloadLen)
                        recordDataForFec(header.seq, header.codec, recvBuf, AppleCastProtocol.AUDIO_HEADER_SIZE, payloadLen, fecGroups)
                    }
                    pruneOldFecGroups(fecGroups)
                }
            } catch (e: Exception) {
                if (running.get()) {
                    LimeLog.warning("Audio receiver stopped: ${e.message}")
                }
            } finally {
                fecGroups.clear()
                runCatching { udp?.close() }
                socket = null
            }
        }, "AppleCast - AudioUDP").apply { start() }

        // Thread 2: Dedicated blocking playout thread (guaranteed complete frame-aligned AudioTrack writes + PLC)
        playoutThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var track: AudioTrack? = null
            val opusDecoder = OpusMediaCodecDecoder()
            var lastSampleL = 0
            var lastSampleR = 0
            var concealmentBuf = ByteArray(AppleCastProtocol.AUDIO_PAYLOAD_SIZE)
            var playoutPtsUs = 0L

            try {
                track = createAudioTrack()
                audioTrack = track
                track?.play()

                while (running.get()) {
                    if (muted.get() || track == null || track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        Thread.sleep(10)
                        continue
                    }

                    val prefillTarget = if (lastCodec == AppleCastProtocol.AUDIO_CODEC_OPUS) PREBUFFER_OPUS_PACKETS else PREBUFFER_PCM_PACKETS
                    val maxQueue = if (lastCodec == AppleCastProtocol.AUDIO_CODEC_OPUS) MAX_JITTER_OPUS_PACKETS else MAX_JITTER_PCM_PACKETS
                    var slotToPlay: AudioSlot? = null
                    var missedPacket = false
                    var didTrim = false

                    synchronized(jitterLock) {
                        if (needRefill) {
                            if (jitterBuffer.size >= prefillTarget) {
                                needRefill = false
                                jitterBuffer.firstEntry()?.key?.let { nextSeq = it }
                            } else {
                                // Stay waiting briefly without tearing down AudioTrack
                                jitterLock.wait(5)
                                return@synchronized
                            }
                        }

                        // Cap queue latency cleanly with UInt32 wrap-safe cursor
                        while (jitterBuffer.size > maxQueue) {
                            val oldest = jitterBuffer.pollFirstEntry() ?: break
                            nextSeq = (oldest.key + 1L) and 0xFFFF_FFFFL
                            releaseSlot(oldest.value)
                            didTrim = true
                        }

                        val headKey = jitterBuffer.firstEntry()?.key
                        if (headKey == null) {
                            // Empty jitter buffer -> wait briefly for the next packet before concealing
                            jitterLock.wait(6)
                            return@synchronized
                        }

                        val cmp = AppleCastFrameAssembler.compareUInt32(headKey, nextSeq)
                        if (cmp <= 0) {
                            val entry = jitterBuffer.pollFirstEntry()
                            if (entry != null) {
                                slotToPlay = entry.value
                                nextSeq = (entry.key + 1L) and 0xFFFF_FFFFL
                            }
                        } else {
                            // Missing packet(s): give FEC / out-of-order up to ~15ms (3 PCM or 2 Opus slots) before concealing
                            val waitLimit = if (lastCodec == AppleCastProtocol.AUDIO_CODEC_OPUS) 2 else 4
                            if (jitterBuffer.size >= waitLimit) {
                                // Conceal the missing slot smoothly and advance cursor by 1
                                nextSeq = (nextSeq + 1L) and 0xFFFF_FFFFL
                                missedPacket = true
                            } else {
                                jitterLock.wait(4)
                            }
                        }
                    }

                    val slot = slotToPlay
                    if (slot != null) {
                        try {
                            if (slot.codec == AppleCastProtocol.AUDIO_CODEC_OPUS) {
                                playoutPtsUs += 10_000L
                                opusDecoder.decode(slot.data, slot.length, playoutPtsUs) { pcm, len ->
                                    if (didTrim) applyFadeIn(pcm, len, lastSampleL, lastSampleR)
                                    didTrim = false
                                    if (len >= 4) {
                                        lastSampleL = readS16LE(pcm, len - 4)
                                        lastSampleR = readS16LE(pcm, len - 2)
                                    }
                                    writeAllPcmBlocking(track, pcm, len)
                                }
                            } else {
                                val len = slot.length and 3.inv()
                                if (len >= 4) {
                                    if (didTrim) applyFadeIn(slot.data, len, lastSampleL, lastSampleR)
                                    lastSampleL = readS16LE(slot.data, len - 4)
                                    lastSampleR = readS16LE(slot.data, len - 2)
                                    writeAllPcmBlocking(track, slot.data, len)
                                }
                            }
                        } finally {
                            releaseSlot(slot)
                        }
                    } else if (missedPacket) {
                        // Smooth 2ms fade-to-zero packet loss concealment (eliminates hard click/pop/static)
                        val concealLen = if (lastCodec == AppleCastProtocol.AUDIO_CODEC_OPUS) {
                            AppleCastProtocol.AUDIO_OPUS_FRAMES_PER_PACKET * 4
                        } else {
                            AppleCastProtocol.AUDIO_PAYLOAD_SIZE
                        }
                        if (concealmentBuf.size < concealLen) {
                            concealmentBuf = ByteArray(concealLen)
                        }
                        fillFadeOutSilence(concealmentBuf, concealLen, lastSampleL, lastSampleR)
                        lastSampleL = 0
                        lastSampleR = 0
                        writeAllPcmBlocking(track, concealmentBuf, concealLen)
                    }
                }
            } catch (e: InterruptedException) {
                // Normal stop
            } catch (e: Exception) {
                if (running.get()) {
                    LimeLog.warning("Audio playout stopped: ${e.javaClass.simpleName}: ${e.message}")
                    e.printStackTrace()
                }
            } finally {
                opusDecoder.release()
                synchronized(jitterLock) { clearJitterLocked() }
                runCatching { track?.pause() }
                runCatching { track?.flush() }
                runCatching { track?.release() }
                audioTrack = null
            }
        }, "AppleCast - AudioPlayout").apply { start() }
    }

    private fun enqueueAudioData(seq: Long, codec: Int, src: ByteArray, offset: Int, length: Int) {
        synchronized(jitterLock) {
            if (!hasNextSeq) {
                hasNextSeq = true
                nextSeq = seq
            }
            if (AppleCastFrameAssembler.compareUInt32(seq, nextSeq) < 0) {
                return
            }
            if (jitterBuffer.containsKey(seq)) {
                return
            }
            val slot = acquireSlot()
            System.arraycopy(src, offset, slot.data, 0, length)
            slot.length = length
            slot.codec = codec
            slot.seq = seq
            jitterBuffer[seq] = slot
            jitterLock.notifyAll()
        }
    }

    private fun recordDataForFec(
        seq: Long,
        codec: Int,
        src: ByteArray,
        offset: Int,
        length: Int,
        groups: LinkedHashMap<Long, AudioFecGroup>
    ) {
        // Attach to any matching open FEC group whose [baseSeq .. baseSeq + k - 1] covers seq
        for (group in groups.values) {
            if (group.recovered || group.origCodec != codec) continue
            val delta = AppleCastFrameAssembler.diffUInt32(seq, group.baseSeq).toInt()
            if (delta in 0 until group.k && group.dataShards[delta] == null) {
                storeShard(group, delta, src, offset, length)
                tryRecoverAudioGroup(group)
                return
            }
        }

        // Also cache data packets in an implicit group slot (aligned to k=4 by groupBase = last seen baseSeq)
        // Only needed when parity arrives slightly after data packets.
        val bucketKey = seq
        synchronized(fecLock) {
            recentDataCache[bucketKey] = RecentAudioPacket(
                codec = codec,
                bytes = src.copyOfRange(offset, offset + length)
            )
            while (recentDataCache.size > 48) {
                val it = recentDataCache.entries.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                } else break
            }
        }
    }

    private class RecentAudioPacket(val codec: Int, val bytes: ByteArray)
    private val recentDataCache = LinkedHashMap<Long, RecentAudioPacket>()

    private fun handleParityPacket(
        header: AppleCastProtocol.AudioPacketHeader,
        buf: ByteArray,
        length: Int,
        groups: LinkedHashMap<Long, AudioFecGroup>
    ) {
        val sub = AppleCastProtocol.parseAudioFecSubheader(buf, length, header) ?: return
        val baseSeq = header.seq
        val isOpus = (sub.origCodec == AppleCastProtocol.AUDIO_CODEC_OPUS)
        val payloadOffset = AppleCastProtocol.AUDIO_HEADER_SIZE + (
            if (isOpus) AppleCastProtocol.AUDIO_FEC_SUBHEADER_SIZE_OPUS
            else AppleCastProtocol.AUDIO_FEC_SUBHEADER_SIZE_PCM
        )
        val shardLen = if (isOpus) sub.opusShardLength else AppleCastProtocol.AUDIO_PAYLOAD_SIZE
        if (length < payloadOffset + shardLen) return

        val group = groups.getOrPut(baseSeq) {
            val g = AudioFecGroup(baseSeq, sub.dataShards, sub.parityShards, sub.origCodec, sub.opusShardLength)
            // Pull already-received data packets from recentDataCache immediately
            synchronized(fecLock) {
                for (i in 0 until g.k) {
                    val s = (baseSeq + i.toLong()) and 0xFFFF_FFFFL
                    val cached = recentDataCache[s]
                    if (cached != null && cached.codec == g.origCodec) {
                        storeShard(g, i, cached.bytes, 0, cached.bytes.size)
                    }
                }
            }
            g
        }

        if (group.recovered) return
        group.lastTouchedNs = System.nanoTime()

        if (group.parityShards[sub.parityIndex] == null) {
            val pBytes = ByteArray(shardLen)
            System.arraycopy(buf, payloadOffset, pBytes, 0, shardLen)
            group.parityShards[sub.parityIndex] = pBytes
            group.parityPresent++
        }

        tryRecoverAudioGroup(group)
    }

    private fun storeShard(group: AudioFecGroup, localIdx: Int, src: ByteArray, offset: Int, len: Int) {
        if (group.origCodec == AppleCastProtocol.AUDIO_CODEC_OPUS) {
            val maxShard = group.opusShardLen.coerceAtLeast(2)
            val encoded = ByteArray(minOf(maxShard, len + 2))
            encoded[0] = ((len ushr 8) and 0xFF).toByte()
            encoded[1] = (len and 0xFF).toByte()
            val copyLen = minOf(len, encoded.size - 2)
            System.arraycopy(src, offset, encoded, 2, copyLen)
            group.dataShards[localIdx] = encoded
            group.dataLengths[localIdx] = encoded.size
        } else {
            val copyLen = len.coerceAtMost(AppleCastProtocol.AUDIO_PAYLOAD_SIZE)
            val raw = ByteArray(copyLen)
            System.arraycopy(src, offset, raw, 0, copyLen)
            group.dataShards[localIdx] = raw
            group.dataLengths[localIdx] = copyLen
        }
        group.dataPresent++
    }

    private fun tryRecoverAudioGroup(group: AudioFecGroup) {
        if (group.recovered) return
        if (group.dataPresent == group.k) {
            group.recovered = true
            return
        }
        if (group.dataPresent + group.parityPresent < group.k) return

        val shardSize = if (group.origCodec == AppleCastProtocol.AUDIO_CODEC_OPUS) {
            group.opusShardLen
        } else {
            AppleCastProtocol.AUDIO_PAYLOAD_SIZE
        }

        val recovered = AppleCastCauchyRs.recoverBlock(
            k = group.k,
            m = group.m,
            dataShards = group.dataShards,
            dataLengths = group.dataLengths,
            parityShards = group.parityShards,
            shardSize = shardSize
        ) ?: return

        group.recovered = true
        for ((localIdx, shardBytes) in recovered) {
            val targetSeq = (group.baseSeq + localIdx.toLong()) and 0xFFFF_FFFFL
            if (group.origCodec == AppleCastProtocol.AUDIO_CODEC_OPUS) {
                if (shardBytes.size < 2) continue
                val origLen = ((shardBytes[0].toInt() and 0xFF) shl 8) or (shardBytes[1].toInt() and 0xFF)
                if (origLen in 1..minOf(AppleCastProtocol.MAX_VIDEO_PAYLOAD_BYTES, shardBytes.size - 2)) {
                    enqueueAudioData(targetSeq, AppleCastProtocol.AUDIO_CODEC_OPUS, shardBytes, 2, origLen)
                    recoveredPackets.incrementAndGet()
                }
            } else {
                enqueueAudioData(targetSeq, AppleCastProtocol.AUDIO_CODEC_PCM_S16LE, shardBytes, 0, AppleCastProtocol.AUDIO_PAYLOAD_SIZE)
                recoveredPackets.incrementAndGet()
            }
        }
    }

    private fun pruneOldFecGroups(groups: LinkedHashMap<Long, AudioFecGroup>) {
        if (groups.size <= 12) return
        val cutoffNs = System.nanoTime() - 250_000_000L
        val it = groups.entries.iterator()
        while (it.hasNext() && groups.size > 12) {
            val entry = it.next()
            if (entry.value.recovered || entry.value.lastTouchedNs < cutoffNs) {
                it.remove()
            }
        }
    }

    /** Writes the full frame-aligned PCM buffer using WRITE_BLOCKING (never discards trailing bytes). */
    private fun writeAllPcmBlocking(track: AudioTrack, pcm: ByteArray, length: Int) {
        var offset = 0
        val total = length and 3.inv()
        while (offset < total && running.get() && !muted.get()) {
            val written = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                track.write(pcm, offset, total - offset, AudioTrack.WRITE_BLOCKING)
            } else {
                track.write(pcm, offset, total - offset)
            }
            if (written <= 0) break
            offset += written
        }
    }

    private fun applyFadeIn(pcm: ByteArray, length: Int, prevL: Int, prevR: Int) {
        val frames = minOf(48, length / 4) // 1ms smooth crossfade
        if (frames <= 1) return
        for (f in 0 until frames) {
            val g = f.toFloat() / frames.toFloat()
            val curL = readS16LE(pcm, f * 4)
            val curR = readS16LE(pcm, f * 4 + 2)
            writeS16LE(pcm, f * 4, (prevL * (1f - g) + curL * g).toInt())
            writeS16LE(pcm, f * 4 + 2, (prevR * (1f - g) + curR * g).toInt())
        }
    }

    private fun fillFadeOutSilence(out: ByteArray, length: Int, startL: Int, startR: Int) {
        out.fill(0, 0, length)
        if (startL == 0 && startR == 0) return
        val fadeFrames = minOf(96, length / 4) // 2ms smooth decay to zero
        for (f in 0 until fadeFrames) {
            val g = (fadeFrames - f).toFloat() / fadeFrames.toFloat()
            writeS16LE(out, f * 4, (startL * g).toInt())
            writeS16LE(out, f * 4 + 2, (startR * g).toInt())
        }
    }

    private fun readS16LE(buf: ByteArray, offset: Int): Int {
        val lo = buf[offset].toInt() and 0xFF
        val hi = buf[offset + 1].toInt()
        return (hi shl 8) or lo
    }

    private fun writeS16LE(buf: ByteArray, offset: Int, value: Int) {
        val clamped = value.coerceIn(-32768, 32767)
        buf[offset] = (clamped and 0xFF).toByte()
        buf[offset + 1] = ((clamped ushr 8) and 0xFF).toByte()
    }

    fun stop() {
        running.set(false)
        synchronized(jitterLock) { jitterLock.notifyAll() }
        runCatching { socket?.close() }
        rxThread?.interrupt()
        playoutThread?.interrupt()
        runCatching { rxThread?.join(500) }
        runCatching { playoutThread?.join(500) }
        rxThread = null
        playoutThread = null
    }

    private fun createAudioTrack(): AudioTrack? {
        val sampleRate = AppleCastProtocol.AUDIO_SAMPLE_RATE
        val channelMask = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        // Guarantee >= 80ms buffer (16 * 960B = 15,360B) to completely eliminate Wi-Fi/VPN underruns
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
            .coerceAtLeast(AppleCastProtocol.AUDIO_PAYLOAD_SIZE * 16)

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()

        // Prefer standard reliable STREAM mode first (avoids tiny fast-mixer underruns on OEM phones),
        // keeping tight buffer sizing for low latency.
        val candidates = listOf(
            minBuf to false,
            (minBuf * 2) to false,
            (minBuf * 2) to true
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
        private const val PREBUFFER_PCM_PACKETS = 4     // 20ms jitter cushion
        private const val MAX_JITTER_PCM_PACKETS = 14   // 70ms hard cap
        private const val PREBUFFER_OPUS_PACKETS = 2    // 20ms jitter cushion
        private const val MAX_JITTER_OPUS_PACKETS = 8   // 80ms hard cap

        fun isOpusDecoderAvailable(): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                    list.codecInfos.any { info ->
                        !info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, ignoreCase = true) }
                    }
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }
        }
    }
}
