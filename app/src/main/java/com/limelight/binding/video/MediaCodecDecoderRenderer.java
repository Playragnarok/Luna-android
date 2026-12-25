package com.limelight.binding.video;

import android.app.Activity;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodec.BufferInfo;
import android.media.MediaCodec.CodecException;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.util.LongSparseArray;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

import com.limelight.BuildConfig;
import com.limelight.LimeLog;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Low-latency MediaCodec Annex-B decoder renderer adapted from Artemis's
 * MediaCodecDecoderRenderer (GPL-3.0) for AppleCast Direct v1 UDP streams.
 *
 * Preserves Artemis's MediaCodecHelper decoder selection, vendor low-latency keys
 * (Qualcomm / MediaTek / Exynos / Kirin / Amlogic / NVIDIA), adaptive playback,
 * Surface.setFrameRate(), codec recovery, and URGENT_DISPLAY immediate rendering.
 *
 * Removes MoonBridge / GameStream / jcodec / Stereo3DRenderer dependencies and adds
 * direct Annex-B Access Unit submission with a keyframe gate.
 */
public class MediaCodecDecoderRenderer {
    public static final int VIDEO_FORMAT_H264 = 0x0001;
    public static final int VIDEO_FORMAT_H265 = 0x0100;

    public static final int DR_OK = 0;
    public static final int DR_NEED_IDR = -1;

    private static final int CR_MAX_TRIES = 10;
    private static final int CR_RECOVERY_TYPE_NONE = 0;
    private static final int CR_RECOVERY_TYPE_FLUSH = 1;
    private static final int CR_RECOVERY_TYPE_RESTART = 2;
    private static final int CR_RECOVERY_TYPE_RESET = 3;

    private static final int CR_FLAG_INPUT_THREAD = 0x1;
    private static final int CR_FLAG_RENDER_THREAD = 0x2;
    private static final int CR_FLAG_ALL = CR_FLAG_INPUT_THREAD | CR_FLAG_RENDER_THREAD;

    private static final int EXCEPTION_REPORT_DELAY_MS = 3000;

    public static final class StatsSnapshot {
        public final float receivedFps;
        public final float renderedFps;
        public final float decodeTimeMs;
        public final long droppedFrames;
        public final String decoderName;
        public final int width;
        public final int height;

        StatsSnapshot(float receivedFps, float renderedFps, float decodeTimeMs,
                      long droppedFrames, String decoderName, int width, int height) {
            this.receivedFps = receivedFps;
            this.renderedFps = renderedFps;
            this.decodeTimeMs = decodeTimeMs;
            this.droppedFrames = droppedFrames;
            this.decoderName = decoderName;
            this.width = width;
            this.height = height;
        }
    }

    private final Context context;
    private final Activity activity;
    private final CrashListener crashListener;
    private final boolean lowLatencyEnabled;
    private final String glRenderer;

    private MediaCodecInfo avcDecoder;
    private MediaCodecInfo hevcDecoder;
    private MediaCodecInfo selectedDecoderInfo;
    private String activeDecoderName = "(none)";

    private MediaCodec videoDecoder;
    private Thread rendererThread;
    private Surface renderTarget;
    private MediaFormat configuredFormat;
    private MediaFormat outputFormat;

    private boolean adaptivePlayback;
    private boolean fusedIdrFrame;
    private boolean submittedCsd;
    private int initialWidth;
    private int initialHeight;
    private int targetFps = 60;
    private int videoFormat = VIDEO_FORMAT_H265;

    private int nextInputBufferIndex = -1;
    private ByteBuffer nextInputBuffer;
    private long lastTimestampUs = -1L;

    private volatile boolean stopping;
    private volatile boolean started;
    private boolean reportedCrash;
    private final AtomicBoolean waitingForKeyframe = new AtomicBoolean(true);
    private final AtomicBoolean outputFormatChangedReported = new AtomicBoolean(false);

    private final AtomicInteger codecRecoveryType = new AtomicInteger(CR_RECOVERY_TYPE_NONE);
    private final Object codecRecoveryMonitor = new Object();
    private int codecRecoveryThreadQuiescedFlags = 0;
    private int codecRecoveryAttempts = 0;

    private RuntimeException initialException;
    private long initialExceptionTimestamp;

    // Decode latency tracking: PTS(us) -> enqueue time (ns)
    private final LongSparseArray<Long> enqueueNsByPtsUs = new LongSparseArray<>();
    private final Object statsLock = new Object();
    private final VideoStats activeWindowVideoStats = new VideoStats();
    private final VideoStats lastWindowVideoStats = new VideoStats();
    private volatile StatsSnapshot latestStatsSnapshot = new StatsSnapshot(0f, 0f, 0f, 0L, "(none)", 0, 0);
    private volatile long externalDroppedFrames = 0L;
    private volatile long decoderDroppedFrames = 0L;

    private int numFramesIn;
    private int numFramesOut;
    private Runnable onFirstFrameRenderedListener;
    private final AtomicBoolean firstFrameRendered = new AtomicBoolean(false);

    public MediaCodecDecoderRenderer(Activity activity,
                                     boolean lowLatencyEnabled,
                                     CrashListener crashListener,
                                     String glRenderer) {
        this.context = activity;
        this.activity = activity;
        this.lowLatencyEnabled = lowLatencyEnabled;
        this.crashListener = crashListener;
        this.glRenderer = glRenderer;

        avcDecoder = findAvcDecoder();
        if (avcDecoder != null) {
            LimeLog.info("Selected AVC decoder: " + avcDecoder.getName());
        } else {
            LimeLog.warning("No AVC decoder found");
        }

        hevcDecoder = findHevcDecoder();
        if (hevcDecoder != null) {
            LimeLog.info("Selected HEVC decoder: " + hevcDecoder.getName());
        } else {
            LimeLog.warning("No HEVC decoder found");
        }
    }

    public void setRenderTarget(Surface renderTarget) {
        this.renderTarget = renderTarget;
    }

    public void setOnFirstFrameRenderedListener(Runnable listener) {
        this.onFirstFrameRenderedListener = listener;
    }

    public boolean isHevcSupported() {
        return hevcDecoder != null;
    }

    public boolean isAvcSupported() {
        return avcDecoder != null;
    }

    public String getActiveDecoderName() {
        return activeDecoderName;
    }

    public void addExternalDroppedFrames(long count) {
        if (count > 0) {
            externalDroppedFrames += count;
            synchronized (statsLock) {
                activeWindowVideoStats.framesLost += (int) Math.min(Integer.MAX_VALUE, count);
                activeWindowVideoStats.totalFrames += (int) Math.min(Integer.MAX_VALUE, count);
            }
        }
    }

    public void notifyPacketLoss() {
        waitingForKeyframe.set(true);
    }

    public boolean isWaitingForKeyframe() {
        return waitingForKeyframe.get();
    }

    public StatsSnapshot getStatsSnapshot() {
        return latestStatsSnapshot;
    }

    private MediaCodecInfo findAvcDecoder() {
        MediaCodecInfo decoder = MediaCodecHelper.findProbableSafeDecoder(
                "video/avc", MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
        if (decoder == null) {
            decoder = MediaCodecHelper.findFirstDecoder("video/avc");
        }
        return decoder;
    }

    private MediaCodecInfo findHevcDecoder() {
        MediaCodecInfo info = MediaCodecHelper.findProbableSafeDecoder("video/hevc", -1);
        if (info != null && !MediaCodecHelper.decoderIsWhitelistedForHevc(info)) {
            LimeLog.info("Found non-whitelisted HEVC decoder, keeping as fallback for AppleCast: " + info.getName());
        }
        return info;
    }

    private MediaFormat createBaseMediaFormat(String mimeType) {
        MediaFormat format = MediaFormat.createVideoFormat(mimeType, initialWidth, initialHeight);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, targetFps);

        if (adaptivePlayback) {
            format.setInteger(MediaFormat.KEY_MAX_WIDTH, Math.max(initialWidth, 1920));
            format.setInteger(MediaFormat.KEY_MAX_HEIGHT, Math.max(initialHeight, 1080));
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        }

        if (lowLatencyEnabled) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                format.setInteger(MediaFormat.KEY_PRIORITY, 0);
            }
        }

        return format;
    }

    private void configureAndStartDecoder(MediaFormat format) {
        LimeLog.info("Configuring MediaCodec with format: " + format);
        videoDecoder.configure(format, renderTarget, null, 0);
        applySurfaceFrameRate(renderTarget, targetFps);

        configuredFormat = format;
        submittedCsd = false;
        waitingForKeyframe.set(true);
        lastTimestampUs = -1L;

        videoDecoder.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);
        videoDecoder.start();

        // Runtime PARAMETER_KEY_LOW_LATENCY hint (Android 11+)
        if (lowLatencyEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_LOW_LATENCY, 1);
                videoDecoder.setParameters(params);
            } catch (Throwable ignored) {}
        }

        try {
            activeDecoderName = videoDecoder.getName();
            LimeLog.info("Started decoder: " + activeDecoderName);
            MediaFormat inFmt = videoDecoder.getInputFormat();
            MediaFormat outFmt = videoDecoder.getOutputFormat();
            LimeLog.info("Negotiated input format: " + inFmt);
            LimeLog.info("Negotiated output format: " + outFmt);
        } catch (Throwable t) {
            LimeLog.info("Decoder metadata unavailable after start");
        }
    }

    private boolean tryConfigureDecoder(MediaCodecInfo decoderInfo, MediaFormat format, boolean throwOnError) {
        boolean configured = false;
        try {
            videoDecoder = MediaCodec.createByCodecName(decoderInfo.getName());
            configureAndStartDecoder(format);
            configured = true;
        } catch (IllegalArgumentException | IllegalStateException e) {
            e.printStackTrace();
            if (throwOnError) {
                throw e;
            }
        } catch (IOException e) {
            e.printStackTrace();
            if (throwOnError) {
                throw new RuntimeException(e);
            }
        } finally {
            if (!configured && videoDecoder != null) {
                try {
                    videoDecoder.release();
                } catch (Throwable ignored) {}
                videoDecoder = null;
            }
        }
        return configured;
    }

    public int setup(int format, int width, int height, int fps) {
        this.videoFormat = format;
        this.initialWidth = Math.max(16, width);
        this.initialHeight = Math.max(16, height);
        this.targetFps = fps > 0 ? fps : 60;

        synchronized (statsLock) {
            activeWindowVideoStats.clear();
            lastWindowVideoStats.clear();
            activeWindowVideoStats.measurementStartTimestamp = SystemClock.uptimeMillis();
        }
        enqueueNsByPtsUs.clear();
        firstFrameRendered.set(false);
        outputFormatChangedReported.set(false);

        String mimeType;
        if (format == VIDEO_FORMAT_H264) {
            mimeType = "video/avc";
            selectedDecoderInfo = avcDecoder;
        } else if (format == VIDEO_FORMAT_H265) {
            mimeType = "video/hevc";
            selectedDecoderInfo = hevcDecoder;
        } else {
            LimeLog.severe("Unsupported video format: " + format);
            return -3;
        }

        if (selectedDecoderInfo == null) {
            LimeLog.severe("No hardware decoder available for " + mimeType);
            return -1;
        }

        adaptivePlayback = MediaCodecHelper.decoderSupportsAdaptivePlayback(selectedDecoderInfo, mimeType);
        fusedIdrFrame = MediaCodecHelper.decoderSupportsFusedIdrFrame(selectedDecoderInfo, mimeType);

        if (lowLatencyEnabled) {
            // Try Artemis low-latency presets from most aggressive to safest fallback
            for (int tryNumber = 0; ; tryNumber++) {
                LimeLog.info("Decoder configuration try: " + tryNumber);
                MediaFormat mediaFormat = createBaseMediaFormat(mimeType);
                boolean newFormat = MediaCodecHelper.setDecoderLowLatencyOptions(
                        mediaFormat, selectedDecoderInfo, true, tryNumber);
                if (tryNumber == 0) {
                    MediaCodecHelper.applyExtraVendorOptions(mediaFormat, selectedDecoderInfo.getName());
                }
                if (tryConfigureDecoder(selectedDecoderInfo, mediaFormat, false)) {
                    return 0;
                }
                if (!newFormat || tryNumber >= 6) {
                    break;
                }
            }
        }

        // Plain fallback (also used when lowLatencyEnabled == false)
        MediaFormat fallbackFormat = createBaseMediaFormat(mimeType);
        if (!tryConfigureDecoder(selectedDecoderInfo, fallbackFormat, false)) {
            return -5;
        }
        return 0;
    }

    public void start() {
        if (started || videoDecoder == null) {
            return;
        }
        stopping = false;
        started = true;
        startRendererThread();
    }

    private void startRendererThread() {
        rendererThread = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);

            float displayHz = 60f;
            try {
                WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
                Display display = wm != null ? wm.getDefaultDisplay() : null;
                if (display != null && display.getRefreshRate() > 0f) {
                    displayHz = display.getRefreshRate();
                }
            } catch (Throwable ignored) {}

            BufferInfo info = new BufferInfo();
            long lastOutputNs = System.nanoTime();

            while (!stopping) {
                try {
                    int timeoutUs = lowLatencyEnabled ? 2000 : 8000;
                    int outIndex = videoDecoder.dequeueOutputBuffer(info, timeoutUs);

                    if (outIndex >= 0) {
                        int lastIndex = outIndex;
                        long lastPtsUs = info.presentationTimeUs;
                        numFramesOut++;

                        // Drain queued buffers immediately and render only the newest frame
                        // to prevent latency buildup on Wi-Fi/VPN bursts.
                        while ((outIndex = videoDecoder.dequeueOutputBuffer(info, 0)) >= 0) {
                            try {
                                videoDecoder.releaseOutputBuffer(lastIndex, false);
                                decoderDroppedFrames++;
                            } catch (IllegalStateException ignored) {}
                            lastIndex = outIndex;
                            lastPtsUs = info.presentationTimeUs;
                            numFramesOut++;
                        }

                        long nowNs = System.nanoTime();
                        try {
                            if (lowLatencyEnabled || displayHz >= 90f) {
                                // Immediate presentation at next VSYNC
                                videoDecoder.releaseOutputBuffer(lastIndex, true);
                            } else {
                                videoDecoder.releaseOutputBuffer(lastIndex, nowNs);
                            }
                        } catch (Throwable t) {
                            try {
                                videoDecoder.releaseOutputBuffer(lastIndex, true);
                            } catch (Throwable ignored) {}
                        }

                        lastOutputNs = nowNs;
                        updateDecodeLatencyStats(lastPtsUs);

                        synchronized (statsLock) {
                            activeWindowVideoStats.totalFramesRendered++;
                        }

                        if (firstFrameRendered.compareAndSet(false, true)) {
                            Runnable listener = onFirstFrameRenderedListener;
                            if (listener != null) {
                                listener.run();
                            }
                        }
                    } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        outputFormat = videoDecoder.getOutputFormat();
                        LimeLog.info("Decoder output format changed: " + outputFormat);
                        if (outputFormat.containsKey(MediaFormat.KEY_WIDTH) &&
                                outputFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
                            int outW = outputFormat.getInteger(MediaFormat.KEY_WIDTH);
                            int outH = outputFormat.getInteger(MediaFormat.KEY_HEIGHT);
                            if (outW > 0 && outH > 0) {
                                initialWidth = outW;
                                initialHeight = outH;
                                outputFormatChangedReported.set(true);
                            }
                        }
                    } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        // Watchdog for stalled C2 decoders when frames are actively being submitted
                        long nowNs = System.nanoTime();
                        if (numFramesIn > 0 && nowNs - lastOutputNs > 1_500_000_000L) {
                            lastOutputNs = nowNs;
                            try {
                                Bundle poke = new Bundle();
                                poke.putInt("priority", 0);
                                if (lowLatencyEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    poke.putInt(MediaCodec.PARAMETER_KEY_LOW_LATENCY, 1);
                                }
                                videoDecoder.setParameters(poke);
                            } catch (Throwable ignored) {}
                        }
                    }
                } catch (IllegalStateException e) {
                    handleDecoderException(e);
                } finally {
                    doCodecRecoveryIfRequired(CR_FLAG_RENDER_THREAD);
                }
            }
        }, "AppleCast - VideoRenderer");
        rendererThread.setPriority(Thread.NORM_PRIORITY + 2);
        rendererThread.start();
    }

    private void updateDecodeLatencyStats(long presentationTimeUs) {
        Long enqNs;
        synchronized (enqueueNsByPtsUs) {
            enqNs = enqueueNsByPtsUs.get(presentationTimeUs);
            if (enqNs != null) {
                enqueueNsByPtsUs.delete(presentationTimeUs);
            }
            // Guard against unbounded map growth on dropped frames
            if (enqueueNsByPtsUs.size() > 64) {
                enqueueNsByPtsUs.removeAt(0);
            }
        }
        if (enqNs != null) {
            long decMs = (System.nanoTime() - enqNs) / 1_000_000L;
            if (decMs >= 0 && decMs < 1000) {
                synchronized (statsLock) {
                    activeWindowVideoStats.decoderTimeMs += decMs;
                    activeWindowVideoStats.totalTimeMs += decMs;
                }
            }
        }
    }

    private void maybeRollStatsWindow() {
        long now = SystemClock.uptimeMillis();
        synchronized (statsLock) {
            if (activeWindowVideoStats.measurementStartTimestamp == 0) {
                activeWindowVideoStats.measurementStartTimestamp = now;
                return;
            }
            if (now >= activeWindowVideoStats.measurementStartTimestamp + 1000) {
                VideoStats combined = new VideoStats();
                combined.add(lastWindowVideoStats);
                combined.add(activeWindowVideoStats);
                VideoStatsFps fps = combined.getFps();
                float decodeTimeMs = combined.totalFramesReceived > 0
                        ? (float) combined.decoderTimeMs / combined.totalFramesReceived
                        : 0f;

                latestStatsSnapshot = new StatsSnapshot(
                        fps.receivedFps,
                        fps.renderedFps,
                        decodeTimeMs,
                        externalDroppedFrames + decoderDroppedFrames,
                        activeDecoderName,
                        initialWidth,
                        initialHeight
                );

                lastWindowVideoStats.copy(activeWindowVideoStats);
                activeWindowVideoStats.clear();
                activeWindowVideoStats.measurementStartTimestamp = now;
            }
        }
    }

    private boolean fetchNextInputBuffer() {
        return fetchNextInputBuffer(2);
    }

    private boolean fetchNextInputBuffer(int maxRetries) {
        if (nextInputBuffer != null) {
            return true;
        }
        if (videoDecoder == null || stopping) {
            return false;
        }

        boolean recovered = false;
        try {
            int retries = 0;
            while (nextInputBufferIndex < 0 && !stopping && retries < maxRetries) {
                nextInputBufferIndex = videoDecoder.dequeueInputBuffer(10000);
                retries++;
            }
            if (nextInputBufferIndex >= 0) {
                nextInputBuffer = videoDecoder.getInputBuffer(nextInputBufferIndex);
                if (nextInputBuffer == null) {
                    nextInputBufferIndex = -1;
                } else {
                    nextInputBuffer.clear();
                }
            }
        } catch (IllegalStateException e) {
            handleDecoderException(e);
            return false;
        } finally {
            recovered = doCodecRecoveryIfRequired(CR_FLAG_INPUT_THREAD);
        }

        if (recovered) {
            return false;
        }
        return nextInputBuffer != null;
    }

    private boolean queueNextInputBuffer(int length, long timestampUs, int codecFlags) {
        if (videoDecoder == null || nextInputBufferIndex < 0) {
            return false;
        }
        boolean recovered = false;
        try {
            videoDecoder.queueInputBuffer(nextInputBufferIndex, 0, length, timestampUs, codecFlags);
            if ((codecFlags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                synchronized (enqueueNsByPtsUs) {
                    enqueueNsByPtsUs.put(timestampUs, System.nanoTime());
                }
            }
            nextInputBufferIndex = -1;
            nextInputBuffer = null;
            return true;
        } catch (IllegalStateException e) {
            if (handleDecoderException(e) && nextInputBuffer != null) {
                nextInputBuffer.clear();
            } else {
                nextInputBufferIndex = -1;
                nextInputBuffer = null;
            }
            return false;
        } finally {
            recovered = doCodecRecoveryIfRequired(CR_FLAG_INPUT_THREAD);
            if (recovered) {
                waitingForKeyframe.set(true);
            }
        }
    }

    /**
     * Submit a complete Annex-B Access Unit directly from AppleCastFrameAssembler.
     *
     * Keyframe gate: after startup, packet loss, or codec recovery, P-frames are ignored
     * until a keyframe arrives (returns DR_NEED_IDR).
     */
    public int submitAccessUnit(byte[] data, int length, boolean isKeyframe, long timestampUs) {
        if (stopping || videoDecoder == null || data == null || length <= 0) {
            return DR_OK;
        }

        if (waitingForKeyframe.get()) {
            if (!isKeyframe) {
                return DR_NEED_IDR;
            }
            waitingForKeyframe.set(false);
        }

        synchronized (statsLock) {
            activeWindowVideoStats.totalFramesReceived++;
            activeWindowVideoStats.totalFrames++;
        }
        maybeRollStatsWindow();

        // For keyframes when CSD hasn't been sent yet or decoder doesn't support fused IDR frames,
        // split leading parameter sets (VPS/SPS/PPS) and submit them as BUFFER_FLAG_CODEC_CONFIG first.
        int vclOffset = 0;
        if (isKeyframe && (!submittedCsd || !fusedIdrFrame)) {
            int splitOffset = findFirstVclOffset(data, length, videoFormat == VIDEO_FORMAT_H265);
            if (splitOffset > 0 && splitOffset < length) {
                if (!fetchNextInputBuffer()) {
                    waitingForKeyframe.set(true);
                    return DR_NEED_IDR;
                }
                if (splitOffset <= nextInputBuffer.capacity()) {
                    nextInputBuffer.put(data, 0, splitOffset);
                    if (!queueNextInputBuffer(splitOffset, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) {
                        waitingForKeyframe.set(true);
                        return DR_NEED_IDR;
                    }
                    submittedCsd = true;
                    vclOffset = splitOffset;
                }
            }
        }

        // Give keyframes extra wait retries so a freshly arrived IDR isn't dropped by a momentary stall
        int inputRetries = isKeyframe ? 4 : 2;
        if (!fetchNextInputBuffer(inputRetries)) {
            if (isKeyframe) {
                waitingForKeyframe.set(true);
            }
            return DR_NEED_IDR;
        }

        int payloadLength = length - vclOffset;
        if (payloadLength > nextInputBuffer.capacity()) {
            LimeLog.warning("Access unit (" + payloadLength + " bytes) exceeds input buffer capacity (" + nextInputBuffer.capacity() + ")");
            waitingForKeyframe.set(true);
            return DR_NEED_IDR;
        }

        long ptsUs = timestampUs > 0 ? timestampUs : SystemClock.elapsedRealtimeNanos() / 1000L;
        if (ptsUs <= lastTimestampUs) {
            ptsUs = lastTimestampUs + 1;
        }
        lastTimestampUs = ptsUs;

        nextInputBuffer.put(data, vclOffset, payloadLength);

        int codecFlags = isKeyframe ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
        numFramesIn++;
        if (!queueNextInputBuffer(payloadLength, ptsUs, codecFlags)) {
            waitingForKeyframe.set(true);
            return DR_NEED_IDR;
        }

        if (isKeyframe && !submittedCsd) {
            submittedCsd = true;
        }

        return DR_OK;
    }

    /**
     * Find byte offset of the first non-CSD (VCL / slice) Annex-B NALU.
     * For HEVC: VPS=32, SPS=33, PPS=34, AUD=35, Prefix SEI=39.
     * For H.264: SPS=7, PPS=8, AUD=9, SEI=6.
     */
    public static int findFirstVclOffset(byte[] data, int length, boolean isHevc) {
        int i = 0;
        while (i + 3 < length) {
            int startCodeLen = 0;
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                startCodeLen = 3;
            } else if (i + 4 < length && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
                startCodeLen = 4;
            }

            if (startCodeLen > 0) {
                int nalHeaderPos = i + startCodeLen;
                if (nalHeaderPos >= length) {
                    break;
                }
                int nalType;
                boolean isNonVclHeader;
                if (isHevc) {
                    nalType = (data[nalHeaderPos] >> 1) & 0x3F;
                    isNonVclHeader = (nalType == 32 || nalType == 33 || nalType == 34 || nalType == 35 || nalType == 39);
                } else {
                    nalType = data[nalHeaderPos] & 0x1F;
                    isNonVclHeader = (nalType == 6 || nalType == 7 || nalType == 8 || nalType == 9);
                }
                if (!isNonVclHeader) {
                    return i;
                }
                i = nalHeaderPos + 1;
            } else {
                i++;
            }
        }
        return 0;
    }

    private boolean doCodecRecoveryIfRequired(int quiescenceFlag) {
        if (codecRecoveryType.get() == CR_RECOVERY_TYPE_NONE) {
            return false;
        }

        synchronized (codecRecoveryMonitor) {
            codecRecoveryThreadQuiescedFlags |= quiescenceFlag;
            if (codecRecoveryThreadQuiescedFlags == CR_FLAG_ALL) {
                nextInputBuffer = null;
                nextInputBufferIndex = -1;
                enqueueNsByPtsUs.clear();

                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_FLUSH) {
                    LimeLog.warning("Flushing decoder");
                    try {
                        videoDecoder.flush();
                        waitingForKeyframe.set(true);
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalStateException e) {
                        codecRecoveryType.set(CR_RECOVERY_TYPE_RESTART);
                    }
                }

                if (codecRecoveryType.get() != CR_RECOVERY_TYPE_NONE) {
                    codecRecoveryAttempts++;
                    LimeLog.info("Codec recovery attempt: " + codecRecoveryAttempts);
                }

                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_RESTART) {
                    try {
                        videoDecoder.stop();
                        configureAndStartDecoder(configuredFormat);
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalArgumentException e) {
                        stopping = true;
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalStateException e) {
                        codecRecoveryType.set(CR_RECOVERY_TYPE_RESET);
                    }
                }

                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_RESET) {
                    try {
                        videoDecoder.reset();
                        configureAndStartDecoder(configuredFormat);
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalArgumentException e) {
                        stopping = true;
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalStateException e) {
                        LimeLog.warning("Recreating decoder after reset failure");
                        try {
                            videoDecoder.release();
                        } catch (Throwable ignored) {}
                        int err = setup(videoFormat, initialWidth, initialHeight, targetFps);
                        if (err != 0) {
                            stopping = true;
                            if (!reportedCrash && crashListener != null) {
                                reportedCrash = true;
                                crashListener.notifyCrash(new IllegalStateException("Decoder recreate failed: " + err));
                            }
                        }
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    }
                }

                codecRecoveryThreadQuiescedFlags = 0;
                codecRecoveryMonitor.notifyAll();
            } else {
                while (codecRecoveryType.get() != CR_RECOVERY_TYPE_NONE) {
                    try {
                        codecRecoveryMonitor.wait(1000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        return true;
    }

    private boolean handleDecoderException(IllegalStateException e) {
        if (stopping) {
            return false;
        }
        if (e instanceof CodecException) {
            CodecException ce = (CodecException) e;
            if (ce.isTransient()) {
                LimeLog.warning(ce.getDiagnosticInfo());
                return true;
            }
            LimeLog.severe(ce.getDiagnosticInfo());
            if (codecRecoveryAttempts < CR_MAX_TRIES) {
                if (ce.isRecoverable()) {
                    codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESTART);
                } else {
                    if (!codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESET)) {
                        codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_RESTART, CR_RECOVERY_TYPE_RESET);
                    }
                }
                return false;
            }
        } else if (codecRecoveryAttempts < CR_MAX_TRIES) {
            codecRecoveryType.set(CR_RECOVERY_TYPE_RESET);
            return false;
        }

        if (codecRecoveryType.get() == CR_RECOVERY_TYPE_NONE) {
            if (initialException != null) {
                if (SystemClock.uptimeMillis() - initialExceptionTimestamp >= EXCEPTION_REPORT_DELAY_MS) {
                    if (!reportedCrash && crashListener != null) {
                        reportedCrash = true;
                        crashListener.notifyCrash(initialException);
                    }
                    stopping = true;
                }
            } else {
                initialException = new RuntimeException(
                        "MediaCodec error (" + activeDecoderName + ", " + initialWidth + "x" + initialHeight +
                                (BuildConfig.DEBUG ? ")\n" : ") | ") + e.getMessage(), e);
                initialExceptionTimestamp = SystemClock.uptimeMillis();
            }
        }
        return false;
    }

    private void applySurfaceFrameRate(Surface surface, int fps) {
        if (surface == null || fps <= 0) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                surface.setFrameRate((float) fps, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
                LimeLog.info("Applied Surface frame rate: " + fps + " Hz");
            }
        } catch (Throwable ignored) {}
    }

    public void prepareForStop() {
        stopping = true;
        if (rendererThread != null) {
            rendererThread.interrupt();
        }
        synchronized (codecRecoveryMonitor) {
            codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
            codecRecoveryMonitor.notifyAll();
        }
    }

    public void stop() {
        prepareForStop();
        if (rendererThread != null) {
            try {
                rendererThread.join(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            rendererThread = null;
        }
        started = false;
    }

    public void cleanup() {
        stop();
        if (videoDecoder != null) {
            try {
                videoDecoder.stop();
            } catch (Throwable ignored) {}
            try {
                videoDecoder.release();
            } catch (Throwable ignored) {}
            videoDecoder = null;
        }
        nextInputBuffer = null;
        nextInputBufferIndex = -1;
    }
}
