package com.limelight.applecast.stream

import android.os.Process
import android.os.SystemClock
import com.limelight.LimeLog
import com.limelight.binding.video.MediaCodecDecoderRenderer
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages an AppleCast Diana v1.1 (Sunshine-native RS-FEC) UDP streaming session:
 * - Control backchannel UDP 1999 (HELLO + fec/fecPercent, HELLO_ACK, 1s KEEPALIVE/PONG, 1s LOSS_STATS, REQUEST_IDR, BYE)
 * - Video UDP 1997 (SO_RCVBUF = 4 MB requested) -> non-blocking pooled frame queue -> dedicated MediaCodec submit thread
 * - Strict RS-FEC recovery: NEVER requests IDR on a single missing data packet while FEC is active;
 *   only sends REQUEST_IDR when a block/frame is unrecoverable (>= 800ms LAN, >= 1500ms VPN/WAN).
 * - Backward compatible when HELLO_ACK.fec is false or absent.
 */
class AppleCastSession(
    private val hostIp: String,
    private val videoPort: Int,
    private val audioPort: Int,
    private val controlPort: Int,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrateMbps: Int,
    private val codecName: String,
    private val audioEnabled: Boolean,
    private val useOpusAudio: Boolean = false,
    private val isVpnRoute: Boolean = false,
    private val decoder: MediaCodecDecoderRenderer,
    private val callback: Callback
) {
    enum class State {
        CONNECTING,
        WAITING_ACK,
        STREAMING,
        DISCONNECTED,
        ERROR
    }

    data class LiveMetrics(
        val rttMs: Long,
        val bitrateMbps: Double,
        val framesDropped: Long,
        val framesCompleted: Long,
        val idrRequestsSent: Long,
        val queueDropped: Long,
        val receiveBufferKb: Int,
        val fecEnabled: Boolean,
        val fecPercent: Int,
        val fecRecoveredPackets: Long,
        val lastLossPct: Double,
        val engine: String,
        val receivedFps: Float,
        val renderedFps: Float,
        val decodeTimeMs: Float,
        val decoderName: String,
        val videoWidth: Int,
        val videoHeight: Int
    )

    interface Callback {
        fun onStateChanged(state: State, message: String? = null)
        fun onHelloAck(width: Int, height: Int, fps: Int, codec: String)
        fun onMetricsUpdated(metrics: LiveMetrics)
    }

    private class QueuedFrame(
        val data: ByteArray,
        val length: Int,
        val isKeyframe: Boolean,
        val timestampUs: Long
    )

    val sessionId: String = UUID.randomUUID().toString()

    private val running = AtomicBoolean(false)
    private val helloAckReceived = AtomicBoolean(false)
    private val lastIdrRequestMs = AtomicLong(0L)
    private val idrRequestsSent = AtomicLong(0L)
    private val queueDropped = AtomicLong(0L)
    private val rxBytesTotal = AtomicLong(0L)
    private val rttMs = AtomicLong(-1L)
    private val lastHostActivityMs = AtomicLong(0L)

    @Volatile private var actualRcvBufKb = 0
    @Volatile private var fecActive = false
    @Volatile private var negotiatedFecPercent = 0
    @Volatile private var negotiatedEngine = ""
    @Volatile private var negotiatedAudioCodec = "pcm"
    @Volatile private var negotiatedAudioFec = false
    @Volatile private var lastLossPct = 0.0

    private val keepaliveSentAt = ConcurrentHashMap<Long, Long>()
    private val frameBufferPool = ConcurrentLinkedQueue<ByteArray>()
    private val submitQueue = LinkedBlockingQueue<QueuedFrame>(SUBMIT_QUEUE_CAPACITY)
    private var controlExecutor: ExecutorService? = null

    private var controlSocket: DatagramSocket? = null
    private var videoSocket: DatagramSocket? = null
    private var controlThread: Thread? = null
    private var keepaliveThread: Thread? = null
    private var videoThread: Thread? = null
    private var submitThread: Thread? = null
    private var audioPlayer: AppleCastAudioPlayer? = null
    private var resolvedHost: InetAddress? = null

    private val assembler = AppleCastFrameAssembler(
        maxFrameLag = if (isVpnRoute) AppleCastFrameAssembler.VPN_MAX_FRAME_LAG else AppleCastFrameAssembler.DEFAULT_MAX_FRAME_LAG,
        fecEnabled = false,
        onFrameComplete = { frame ->
            enqueueFrameForDecoder(frame)
        },
        onFrameUnrecoverable = { dropped ->
            decoder.addExternalDroppedFrames(dropped.toLong())
            decoder.notifyPacketLoss()
            requestIdrRateLimited("unrecoverable_$dropped")
        }
    )

    private fun acquireFrameBuffer(minSize: Int): ByteArray {
        val candidate = frameBufferPool.poll()
        if (candidate != null && candidate.size >= minSize) {
            return candidate
        }
        var size = maxOf(minSize, DEFAULT_FRAME_BUFFER_BYTES)
        if (size > DEFAULT_FRAME_BUFFER_BYTES) {
            size = ((size + 65535) / 65536) * 65536
        }
        return ByteArray(size)
    }

    private fun recycleFrameBuffer(buf: ByteArray) {
        if (frameBufferPool.size < SUBMIT_QUEUE_CAPACITY + 2 && buf.size <= MAX_POOLED_FRAME_BYTES) {
            frameBufferPool.offer(buf)
        }
    }

    private fun enqueueFrameForDecoder(frame: AppleCastFrameAssembler.AssembledFrame) {
        val buf = acquireFrameBuffer(frame.length)
        System.arraycopy(frame.data, 0, buf, 0, frame.length)
        val queued = QueuedFrame(buf, frame.length, frame.isKeyframe, frame.timestampUs)

        // Never block VideoUDP socket thread!
        while (!submitQueue.offer(queued)) {
            if (frame.isKeyframe) {
                val evicted = submitQueue.poll() ?: break
                recycleFrameBuffer(evicted.data)
                queueDropped.incrementAndGet()
            } else {
                val evicted = submitQueue.poll()
                if (evicted != null) {
                    recycleFrameBuffer(evicted.data)
                    queueDropped.incrementAndGet()
                }
                if (!submitQueue.offer(queued)) {
                    recycleFrameBuffer(buf)
                    queueDropped.incrementAndGet()
                    decoder.notifyPacketLoss()
                    requestIdrRateLimited("submit_queue_full")
                    return
                }
                break
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        callback.onStateChanged(State.CONNECTING)
        controlExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "AppleCast - ControlCmd").apply { isDaemon = true }
        }

        Thread({
            try {
                val addr = InetAddress.getByName(hostIp)
                resolvedHost = addr

                startControlChannel(addr)
                startSubmitThread()
                startVideoReceiver(addr)
                if (audioEnabled && audioPort > 0) {
                    audioPlayer = AppleCastAudioPlayer(
                        hostAddress = addr,
                        audioPort = audioPort,
                        initialMuted = false,
                        onRxBytes = { bytes ->
                            rxBytesTotal.addAndGet(bytes.toLong())
                            lastHostActivityMs.set(SystemClock.elapsedRealtime())
                        }
                    ).also { it.start() }
                }
                lastHostActivityMs.set(SystemClock.elapsedRealtime())
            } catch (e: Exception) {
                LimeLog.severe("AppleCastSession failed to start: ${e.message}")
                if (running.get()) {
                    callback.onStateChanged(State.ERROR, e.message ?: "Connection error")
                }
                stop(sendBye = false)
            }
        }, "AppleCast - SessionInit").start()
    }

    fun setMuted(muted: Boolean) {
        audioPlayer?.setMuted(muted)
    }

    fun isMuted(): Boolean = audioPlayer?.isMuted() ?: !audioEnabled

    fun forceKeyframe() {
        decoder.notifyPacketLoss()
        requestIdrRateLimited("user_forced", bypassRateLimit = true)
    }

    fun stop(sendBye: Boolean = true) {
        if (!running.compareAndSet(true, false)) return

        if (sendBye) {
            val addr = resolvedHost
            val sock = controlSocket
            if (addr != null && sock != null && !sock.isClosed) {
                val payload = AppleCastProtocol.buildByeJson(sessionId).toByteArray(Charsets.UTF_8)
                runCatching {
                    sock.send(DatagramPacket(payload, payload.size, addr, controlPort))
                }
            }
        }

        audioPlayer?.stop()
        audioPlayer = null

        runCatching { videoSocket?.close() }
        runCatching { controlSocket?.close() }

        videoThread?.interrupt()
        submitThread?.interrupt()
        controlThread?.interrupt()
        keepaliveThread?.interrupt()

        runCatching { videoThread?.join(500) }
        runCatching { submitThread?.join(500) }
        runCatching { controlThread?.join(500) }
        runCatching { keepaliveThread?.join(500) }

        controlExecutor?.shutdownNow()
        controlExecutor = null

        videoThread = null
        submitThread = null
        controlThread = null
        keepaliveThread = null
        videoSocket = null
        controlSocket = null
        submitQueue.clear()
        frameBufferPool.clear()
        assembler.reset()

        callback.onStateChanged(State.DISCONNECTED)
    }

    private fun startSubmitThread() {
        submitThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            while (running.get()) {
                val frame = try {
                    submitQueue.poll(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    continue
                } ?: continue

                try {
                    val res = decoder.submitAccessUnit(
                        frame.data,
                        frame.length,
                        frame.isKeyframe,
                        frame.timestampUs
                    )
                    if (res == MediaCodecDecoderRenderer.DR_NEED_IDR) {
                        requestIdrRateLimited("decoder_need_idr")
                    }
                } finally {
                    recycleFrameBuffer(frame.data)
                }
            }
        }, "AppleCast - VideoSubmit").apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
    }

    private fun startControlChannel(addr: InetAddress) {
        val sock = DatagramSocket().apply {
            soTimeout = 400
        }
        controlSocket = sock
        callback.onStateChanged(State.WAITING_ACK)

        // Control receive thread
        controlThread = Thread({
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            while (running.get()) {
                try {
                    sock.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }
                val text = String(buf, 0, pkt.length, Charsets.UTF_8)
                for (line in text.lineSequence()) {
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    handleControlMessage(trimmed)
                }
            }
        }, "AppleCast - ControlRX").apply { start() }

        // HELLO retry + ~1s KEEPALIVE + ~1s LOSS_STATS + metrics publisher thread
        keepaliveThread = Thread({
            val preferredAudioCodec = if (audioEnabled && useOpusAudio && AppleCastAudioPlayer.isOpusDecoderAvailable()) {
                "opus"
            } else {
                "pcm"
            }
            val helloBytes = AppleCastProtocol.buildHelloJson(
                sessionId = sessionId,
                width = width,
                height = height,
                fps = fps,
                bitrateMbps = bitrateMbps,
                codec = codecName,
                audio = audioEnabled,
                fec = true,
                fecPercent = AppleCastProtocol.DEFAULT_FEC_PERCENT,
                audioFec = audioEnabled,
                audioCodec = preferredAudioCodec
            ).toByteArray(Charsets.UTF_8)

            var attempt = 0
            while (running.get() && !helloAckReceived.get() && attempt < 6) {
                sendControlRaw(sock, addr, helloBytes)
                attempt++
                sleepQuietly(350)
            }

            if (!helloAckReceived.get() && running.get()) {
                LimeLog.warning("HELLO_ACK not received after $attempt attempts; proceeding with keepalives")
            }

            var lastBytes = rxBytesTotal.get()
            var lastMetricMs = SystemClock.elapsedRealtime()
            var lastKeepaliveMs = 0L

            while (running.get()) {
                val nowWall = System.currentTimeMillis()
                val nowMono = SystemClock.elapsedRealtime()

                if (nowMono - lastKeepaliveMs >= KEEPALIVE_INTERVAL_MS) {
                    keepaliveSentAt[nowWall] = nowMono
                    // Prune stale entries (use Iterator for API 21-23 compatibility)
                    if (keepaliveSentAt.size > 16) {
                        val cutoff = nowMono - 15_000L
                        val iter = keepaliveSentAt.entries.iterator()
                        while (iter.hasNext()) {
                            if (iter.next().value < cutoff) {
                                iter.remove()
                            }
                        }
                    }
                    val ka = AppleCastProtocol.buildKeepaliveJson(sessionId, nowWall)
                        .toByteArray(Charsets.UTF_8)
                    sendControlRaw(sock, addr, ka)
                    lastKeepaliveMs = nowMono
                }

                val elapsedMs = nowMono - lastMetricMs
                if (elapsedMs >= LOSS_STATS_INTERVAL_MS) {
                    // Exit stream immediately when host stops responding (no video/audio/PONG/ACK for >5s)
                    val lastAct = lastHostActivityMs.get()
                    if (lastAct > 0L && nowMono - lastAct > HOST_TIMEOUT_MS) {
                        LimeLog.warning("Host timed out (no packets/PONG for >${HOST_TIMEOUT_MS}ms); disconnecting")
                        stop(sendBye = false)
                        break
                    }

                    val curBytes = rxBytesTotal.get()
                    val deltaBytes = (curBytes - lastBytes).coerceAtLeast(0L)
                    lastBytes = curBytes
                    lastMetricMs = nowMono
                    val mbps = (deltaBytes * 8.0) / (elapsedMs / 1000.0) / 1_000_000.0

                    // Report pre-FEC packet loss & unrecovered droppedFrames to host (~1s interval)
                    val loss = assembler.drainLossStatsSnapshot()
                    lastLossPct = loss.lossPct
                    if (helloAckReceived.get()) {
                        val lossJson = AppleCastProtocol.buildLossStatsJson(
                            sessionId = sessionId,
                            lossPct = loss.lossPct,
                            droppedFrames = loss.droppedFrames
                        ).toByteArray(Charsets.UTF_8)
                        sendControlRaw(sock, addr, lossJson)
                    }

                    // Dynamically widen frame lag window slightly when RTT indicates VPN/WAN
                    val curRtt = rttMs.get()
                    assembler.maxFrameLag = if (isVpnRoute || curRtt >= HIGH_RTT_THRESHOLD_MS) {
                        AppleCastFrameAssembler.VPN_MAX_FRAME_LAG
                    } else {
                        AppleCastFrameAssembler.DEFAULT_MAX_FRAME_LAG
                    }

                    val decStats = decoder.statsSnapshot
                    callback.onMetricsUpdated(
                        LiveMetrics(
                            rttMs = curRtt,
                            bitrateMbps = mbps,
                            framesDropped = decStats.droppedFrames.coerceAtLeast(assembler.framesDropped) + queueDropped.get(),
                            framesCompleted = assembler.framesCompleted,
                            idrRequestsSent = idrRequestsSent.get(),
                            queueDropped = queueDropped.get(),
                            receiveBufferKb = actualRcvBufKb,
                            fecEnabled = fecActive,
                            fecPercent = negotiatedFecPercent,
                            fecRecoveredPackets = assembler.fecRecoveredPacketsTotal,
                            lastLossPct = lastLossPct,
                            engine = negotiatedEngine,
                            receivedFps = decStats.receivedFps,
                            renderedFps = decStats.renderedFps,
                            decodeTimeMs = decStats.decodeTimeMs,
                            decoderName = decStats.decoderName,
                            videoWidth = decStats.width.takeIf { it > 0 } ?: width,
                            videoHeight = decStats.height.takeIf { it > 0 } ?: height
                        )
                    )
                }

                sleepQuietly(200)
            }
        }, "AppleCast - ControlTX").apply { start() }
    }

    private fun handleControlMessage(line: String) {
        val json = runCatching { JSONObject(line) }.getOrNull() ?: return
        val cmd = json.optString("cmd").ifEmpty { json.optString("type") }
        when (cmd.uppercase()) {
            "HELLO_ACK" -> {
                lastHostActivityMs.set(SystemClock.elapsedRealtime())
                if (helloAckReceived.compareAndSet(false, true)) {
                    val ackW = json.optInt("width", width).takeIf { it > 0 } ?: width
                    val ackH = json.optInt("height", height).takeIf { it > 0 } ?: height
                    val ackFps = json.optInt("fps", fps).takeIf { it > 0 } ?: fps
                    val ackCodec = json.optString("codec", codecName).ifEmpty { codecName }
                    val ackFec = json.optBoolean("fec", false)
                    val ackFecPct = if (ackFec) json.optInt("fecPercent", AppleCastProtocol.DEFAULT_FEC_PERCENT) else 0
                    val ackEngine = json.optString("engine", "")
                    val ackAudioFec = json.optBoolean("audioFec", false)
                    val ackAudioCodec = json.optString("audioCodec", "pcm").ifEmpty { "pcm" }

                    fecActive = ackFec
                    negotiatedFecPercent = ackFecPct
                    negotiatedEngine = ackEngine
                    negotiatedAudioFec = ackAudioFec
                    negotiatedAudioCodec = ackAudioCodec
                    assembler.fecEnabled = ackFec
                    LimeLog.info("HELLO_ACK: ${ackW}x${ackH}@${ackFps} $ackCodec fec=$ackFec(${ackFecPct}%) audio=$ackAudioCodec audioFec=$ackAudioFec engine=$ackEngine")

                    callback.onHelloAck(ackW, ackH, ackFps, ackCodec)
                    callback.onStateChanged(State.STREAMING)
                }
            }
            "PONG" -> {
                lastHostActivityMs.set(SystemClock.elapsedRealtime())
                val t = json.optLong("t", -1L)
                val sentMono = if (t > 0) keepaliveSentAt.remove(t) else null
                if (sentMono != null) {
                    val rtt = (SystemClock.elapsedRealtime() - sentMono).coerceAtLeast(0L)
                    rttMs.set(rtt)
                }
            }
            "BYE" -> {
                LimeLog.info("Host sent BYE")
                stop(sendBye = false)
            }
        }
    }

    private fun startVideoReceiver(addr: InetAddress) {
        videoThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket().apply {
                    receiveBufferSize = VIDEO_RCVBUF_BYTES
                    soTimeout = 500
                }
                actualRcvBufKb = sock.receiveBufferSize / 1024
                LimeLog.info("Video UDP SO_RCVBUF granted: ${actualRcvBufKb} KB (requested ${VIDEO_RCVBUF_BYTES / 1024} KB)")
                videoSocket = sock

                // Hole-punch from the exact socket used to receive video (repeat 3 times)
                val punch = DatagramPacket(
                    AppleCastProtocol.VIDEO_HOLE_PUNCH,
                    AppleCastProtocol.VIDEO_HOLE_PUNCH.size,
                    addr,
                    videoPort
                )
                repeat(3) {
                    runCatching { sock.send(punch) }
                    if (it < 2) sleepQuietly(15)
                }

                val buf = ByteArray(AppleCastProtocol.MAX_UDP_PACKET_SIZE)
                val pkt = DatagramPacket(buf, buf.size)
                var gotFirstPacket = false

                while (running.get()) {
                    try {
                        sock.receive(pkt)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }

                    val len = pkt.length
                    rxBytesTotal.addAndGet(len.toLong())
                    lastHostActivityMs.set(SystemClock.elapsedRealtime())

                    val header = AppleCastProtocol.parseVideoHeader(buf, len) ?: continue
                    if (!gotFirstPacket) {
                        gotFirstPacket = true
                        if (!helloAckReceived.get()) {
                            callback.onStateChanged(State.STREAMING)
                        }
                    }

                    if (header.isFecParity) {
                        assembler.pushParityPacket(header, buf, 0, len)
                    } else {
                        val payloadLen = len - AppleCastProtocol.VIDEO_HEADER_SIZE
                        if (payloadLen > 0) {
                            assembler.pushChunk(header, buf, AppleCastProtocol.VIDEO_HEADER_SIZE, payloadLen)
                        }
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    LimeLog.severe("Video receiver error: ${e.message}")
                    callback.onStateChanged(State.ERROR, e.message ?: "Video UDP error")
                }
            } finally {
                runCatching { sock?.close() }
                videoSocket = null
            }
        }, "AppleCast - VideoUDP").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun currentIdrCooldownMs(): Long {
        val curRtt = rttMs.get()
        return if (isVpnRoute || curRtt >= HIGH_RTT_THRESHOLD_MS) {
            IDR_MIN_INTERVAL_VPN_MS
        } else {
            IDR_MIN_INTERVAL_LAN_MS
        }
    }

    private fun requestIdrRateLimited(reason: String, bypassRateLimit: Boolean = false) {
        val addr = resolvedHost ?: return
        val sock = controlSocket ?: return
        if (!running.get() || sock.isClosed) return

        val now = SystemClock.elapsedRealtime()
        val prev = lastIdrRequestMs.get()
        val minInterval = currentIdrCooldownMs()
        if (!bypassRateLimit && now - prev < minInterval) {
            return
        }
        if (!lastIdrRequestMs.compareAndSet(prev, now)) {
            return
        }

        idrRequestsSent.incrementAndGet()
        LimeLog.info("Sending REQUEST_IDR ($reason, minInterval=${minInterval}ms, fec=$fecActive)")
        val bytes = AppleCastProtocol.buildRequestIdrJson(sessionId).toByteArray(Charsets.UTF_8)
        val exec = controlExecutor ?: return
        runCatching {
            exec.execute {
                sendControlRaw(sock, addr, bytes)
            }
        }
    }

    private fun sendControlRaw(sock: DatagramSocket, addr: InetAddress, bytes: ByteArray) {
        if (sock.isClosed || bytes.size > AppleCastProtocol.MAX_CONTROL_DATAGRAM_BYTES) return
        runCatching {
            sock.send(DatagramPacket(bytes, bytes.size, addr, controlPort))
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val VIDEO_RCVBUF_BYTES = 4 * 1024 * 1024 // >= 2 MB required (kernel clamps to rmem_max)
        private const val KEEPALIVE_INTERVAL_MS = 1000L        // Host timeout = 5.0s
        private const val HOST_TIMEOUT_MS = 5000L              // Client disconnects immediately after 5.0s silence
        private const val LOSS_STATS_INTERVAL_MS = 1000L       // Host adaptive FEC update
        private const val IDR_MIN_INTERVAL_LAN_MS = 800L       // Spec: >= 800ms LAN
        private const val IDR_MIN_INTERVAL_VPN_MS = 1500L      // Spec: >= 1500ms VPN/WAN
        private const val HIGH_RTT_THRESHOLD_MS = 30L
        private const val SUBMIT_QUEUE_CAPACITY = 6
        private const val DEFAULT_FRAME_BUFFER_BYTES = 128 * 1024
        private const val MAX_POOLED_FRAME_BYTES = 2 * 1024 * 1024
    }
}
