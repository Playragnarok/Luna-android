package com.limelight.applecast.ui

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import com.google.android.material.button.MaterialButton
import com.limelight.LimeLog
import com.limelight.R
import com.limelight.applecast.data.AppleCastSettings
import com.limelight.applecast.data.AppleCastSettingsStore
import com.limelight.applecast.data.DisplayScaleMode
import com.limelight.applecast.data.OrientationLock
import com.limelight.applecast.stream.AppleCastProtocol
import com.limelight.applecast.stream.AppleCastSession
import com.limelight.binding.video.CrashListener
import com.limelight.binding.video.MediaCodecDecoderRenderer
import com.limelight.ui.StreamView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Display-only fullscreen streaming receiver activity.
 * Resolution and FPS are dictated directly by the AppleCast host.
 * Zero touch/keyboard/mouse/gamepad events are forwarded to macOS.
 * Local gestures summon the control bar or control the YouTube-style resizable Minimal player.
 */
class AppleCastStreamActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var settingsStore: AppleCastSettingsStore
    private lateinit var settings: AppleCastSettings

    private lateinit var streamRoot: FrameLayout
    private lateinit var minimalBackdrop: LinearLayout
    private lateinit var txtMinimalHost: TextView
    private lateinit var txtMinimalMeta: TextView
    private lateinit var videoHostContainer: FrameLayout
    private lateinit var streamView: StreamView
    private lateinit var miniBorderOverlay: View
    private lateinit var miniOverlayControls: FrameLayout
    private lateinit var btnMiniResizeHandle: ImageView
    private lateinit var statusPill: LinearLayout
    private lateinit var txtStreamStatus: TextView
    private lateinit var txtStatsOverlay: TextView
    private lateinit var controlBarContainer: HorizontalScrollView
    private lateinit var btnScaleMode: MaterialButton
    private lateinit var btnMuteToggle: MaterialButton
    private lateinit var btnStatsToggle: MaterialButton

    private var decoder: MediaCodecDecoderRenderer? = null
    private var session: AppleCastSession? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var hostName = "AppleCast Mac"
    private var hostIp = ""
    private var routeLabel = "LAN"
    private var hostWidth = 1920
    private var hostHeight = 1080
    private var hostFps = 60
    private var hostCodec = "hevc"
    private var videoPort = AppleCastProtocol.DEFAULT_VIDEO_PORT
    private var audioPort = AppleCastProtocol.DEFAULT_AUDIO_PORT
    private var controlPort = AppleCastProtocol.DEFAULT_CONTROL_PORT
    private var hostHasAudio = true
    private var initialRttMs = -1L

    private var reqWidth = 1920
    private var reqHeight = 1080
    private var reqFps = 60
    private var reqCodec = "hevc"
    private var videoAspectRatio = 16.0 / 9.0

    private var statsVisible = false
    private var scaleMode = DisplayScaleMode.FIT
    private var surfaceReady = false
    private var isTearingDown = false
    private var pausedForBackground = false

    // Minimal (YouTube-style resizable floating mini-player + system Picture-in-Picture) state
    private var isMinimalMode = false
    private var isEnteringPip = false
    private var pipReceiverRegistered = false
    private var miniWidthPx = 0
    private var miniHeightPx = 0
    private var miniX = 0f
    private var miniY = 0f
    private var miniControlsVisible = true
    private val hideMiniControlsRunnable = Runnable {
        if (isMinimalMode) {
            miniControlsVisible = false
            miniOverlayControls.visibility = View.GONE
        }
    }

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_PIP_TOGGLE_MUTE) return
            val currentSession = session ?: return
            val targetMuted = !currentSession.isMuted()
            currentSession.setMuted(targetMuted)
            updateMuteButtonText(targetMuted)
            updatePipParams()
        }
    }

    // Gesture tracking for fullscreen control bar (3-finger tap / top-edge swipe)
    private var edgeSwipeStartY = -1f
    private var maxPointersInGesture = 0
    private var gestureMovedSignificantly = false

    // Gesture tracking for Minimal player drag / pinch / corner resize
    private lateinit var miniScaleDetector: ScaleGestureDetector
    private lateinit var miniTapDetector: GestureDetector
    private var dragStartRawX = 0f
    private var dragStartRawY = 0f
    private var dragStartViewX = 0f
    private var dragStartViewY = 0f
    private var isDraggingMini = false
    private var isPinchingMini = false

    private var resizeStartRawX = 0f
    private var resizeStartRawY = 0f
    private var resizeStartW = 0
    private var resizeStartH = 0
    private var resizeAnchorRight = 0f
    private var resizeAnchorBottom = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        settingsStore = AppleCastSettingsStore(this)
        settings = settingsStore.load()
        statsVisible = settings.showStatsOverlay
        scaleMode = settings.scaleMode

        readIntentExtras()
        applyOrientationAndWindowFlags()

        setContentView(R.layout.activity_stream)

        streamRoot = findViewById(R.id.streamRoot)
        minimalBackdrop = findViewById(R.id.minimalBackdrop)
        txtMinimalHost = findViewById(R.id.txtMinimalHost)
        txtMinimalMeta = findViewById(R.id.txtMinimalMeta)
        videoHostContainer = findViewById(R.id.videoHostContainer)
        streamView = findViewById(R.id.streamSurfaceView)
        miniBorderOverlay = findViewById(R.id.miniBorderOverlay)
        miniOverlayControls = findViewById(R.id.miniOverlayControls)
        btnMiniResizeHandle = findViewById(R.id.btnMiniResizeHandle)
        statusPill = findViewById(R.id.statusPill)
        txtStreamStatus = findViewById(R.id.txtStreamStatus)
        txtStatsOverlay = findViewById(R.id.txtStatsOverlay)
        controlBarContainer = findViewById(R.id.controlBarContainer)
        btnScaleMode = findViewById(R.id.btnScaleMode)
        btnMuteToggle = findViewById(R.id.btnMuteToggle)
        btnStatsToggle = findViewById(R.id.btnStatsToggle)

        // Resolution and FPS follow the AppleCast host directly
        reqWidth = (hostWidth / 2) * 2
        reqHeight = (hostHeight / 2) * 2
        if (reqWidth < 320 || reqHeight < 240) {
            reqWidth = 1920
            reqHeight = 1080
        }
        reqFps = hostFps.coerceIn(30, 120)
        reqCodec = settings.codec.wireName
        videoAspectRatio = reqWidth.toDouble() / reqHeight.toDouble()

        applyScaleMode(scaleMode, persist = false)
        streamView.setDesiredAspectRatio(videoAspectRatio)
        streamView.holder.addCallback(this)

        txtMinimalHost.text = hostName
        updateMinimalMetaText(reqWidth, reqHeight, reqFps)

        txtStatsOverlay.visibility = if (statsVisible) View.VISIBLE else View.GONE
        txtStreamStatus.text = getString(R.string.stream_connecting, hostName)

        setupControlBar()
        setupMiniPlayer()
        setupGestureInterceptor()
        setupBackHandling()
        registerPipReceiver()
        updatePipParams()
        acquireLowLatencyWifiLock()
        enterImmersiveMode()
    }

    private fun readIntentExtras() {
        hostName = intent.getStringExtra(EXTRA_HOST_NAME) ?: "AppleCast Mac"
        hostIp = intent.getStringExtra(EXTRA_HOST_IP).orEmpty()
        routeLabel = intent.getStringExtra(EXTRA_ROUTE_LABEL) ?: "LAN"
        hostWidth = intent.getIntExtra(EXTRA_HOST_WIDTH, 1920).coerceAtLeast(320)
        hostHeight = intent.getIntExtra(EXTRA_HOST_HEIGHT, 1080).coerceAtLeast(240)
        hostFps = intent.getIntExtra(EXTRA_HOST_FPS, 60).coerceAtLeast(30)
        hostCodec = intent.getStringExtra(EXTRA_HOST_CODEC) ?: "hevc"
        videoPort = intent.getIntExtra(EXTRA_VIDEO_PORT, AppleCastProtocol.DEFAULT_VIDEO_PORT)
        audioPort = intent.getIntExtra(EXTRA_AUDIO_PORT, AppleCastProtocol.DEFAULT_AUDIO_PORT)
        controlPort = intent.getIntExtra(EXTRA_CONTROL_PORT, AppleCastProtocol.DEFAULT_CONTROL_PORT)
        hostHasAudio = intent.getBooleanExtra(EXTRA_HAS_AUDIO, true)
        initialRttMs = intent.getLongExtra(EXTRA_INITIAL_RTT_MS, -1L)
    }

    private fun applyOrientationAndWindowFlags() {
        requestedOrientation = when (settings.orientationLock) {
            OrientationLock.AUTO -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            OrientationLock.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            OrientationLock.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }

        if (settings.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                )
        }
    }

    private fun setupControlBar() {
        findViewById<MaterialButton>(R.id.btnDisconnect).setOnClickListener {
            disconnectAndFinish()
        }

        btnScaleMode.setOnClickListener {
            val next = when (scaleMode) {
                DisplayScaleMode.FIT -> DisplayScaleMode.FILL
                DisplayScaleMode.FILL -> DisplayScaleMode.STRETCH
                DisplayScaleMode.STRETCH -> DisplayScaleMode.FIT
            }
            applyScaleMode(next, persist = true)
        }

        updateMuteButtonText(isMuted = !settings.enableAudio || !hostHasAudio)
        btnMuteToggle.setOnClickListener {
            val currentSession = session ?: return@setOnClickListener
            val targetMuted = !currentSession.isMuted()
            currentSession.setMuted(targetMuted)
            updateMuteButtonText(targetMuted)
            updatePipParams()
        }

        btnStatsToggle.setOnClickListener {
            statsVisible = !statsVisible
            txtStatsOverlay.visibility = if (statsVisible && !isMinimalMode) View.VISIBLE else View.GONE
            settingsStore.updateShowStatsOverlay(statsVisible)
        }

        findViewById<MaterialButton>(R.id.btnMinimal).setOnClickListener {
            enterMinimalOrPip()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupMiniPlayer() {
        val cornerRadiusPx = 12f * resources.displayMetrics.density
        videoHostContainer.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, if (isMinimalMode) cornerRadiusPx else 0f)
            }
        }

        findViewById<ImageButton>(R.id.btnMiniExpand).setOnClickListener {
            exitMinimalMode()
        }
        findViewById<ImageButton>(R.id.btnMiniClose).setOnClickListener {
            disconnectAndFinish()
        }
        findViewById<MaterialButton>(R.id.btnBackdropExpand).setOnClickListener {
            exitMinimalMode()
        }
        findViewById<MaterialButton>(R.id.btnBackdropDisconnect).setOnClickListener {
            disconnectAndFinish()
        }

        // Pinch-to-resize on the mini-player (just like YouTube's resizable mini-player)
        miniScaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isPinchingMini = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!isMinimalMode) return false
                val centerX = miniX + miniWidthPx / 2f
                val centerY = miniY + miniHeightPx / 2f
                val targetW = (miniWidthPx * detector.scaleFactor).roundToInt()
                applyMiniSize(targetW, anchorCenterX = centerX, anchorCenterY = centerY)
                showMiniControlsTemporarily()
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isPinchingMini = false
            }
        })

        // Tap toggles mini controls; double-tap expands straight back to fullscreen
        miniTapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!isMinimalMode) return false
                if (miniControlsVisible) {
                    videoHostContainer.removeCallbacks(hideMiniControlsRunnable)
                    miniControlsVisible = false
                    miniOverlayControls.visibility = View.GONE
                } else {
                    showMiniControlsTemporarily()
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!isMinimalMode) return false
                exitMinimalMode()
                return true
            }
        })

        // Drag / pinch / tap directly on the floating mini-player
        videoHostContainer.setOnTouchListener { _, event ->
            if (!isMinimalMode) return@setOnTouchListener false

            miniScaleDetector.onTouchEvent(event)
            miniTapDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawX = event.rawX
                    dragStartRawY = event.rawY
                    dragStartViewX = miniX
                    dragStartViewY = miniY
                    isDraggingMini = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isPinchingMini && event.pointerCount == 1) {
                        val dx = event.rawX - dragStartRawX
                        val dy = event.rawY - dragStartRawY
                        if (isDraggingMini || abs(dx) > 8f || abs(dy) > 8f) {
                            isDraggingMini = true
                            setMiniPositionClamped(dragStartViewX + dx, dragStartViewY + dy)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDraggingMini = false
                }
            }
            true
        }

        // Top-left corner drag handle for 1-finger / mouse resizing (bottom-right stays anchored)
        btnMiniResizeHandle.setOnTouchListener { _, event ->
            if (!isMinimalMode) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resizeStartRawX = event.rawX
                    resizeStartRawY = event.rawY
                    resizeStartW = miniWidthPx
                    resizeStartH = miniHeightPx
                    resizeAnchorRight = miniX + miniWidthPx
                    resizeAnchorBottom = miniY + miniHeightPx
                    showMiniControlsTemporarily()
                    btnMiniResizeHandle.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = resizeStartRawX - event.rawX
                    val dy = resizeStartRawY - event.rawY
                    // Combine diagonal drag naturally along the aspect ratio
                    val dyScaled = (dy * videoAspectRatio).toFloat()
                    val deltaW = if (abs(dx) >= abs(dyScaled)) dx else dyScaled
                    val targetW = (resizeStartW + deltaW).roundToInt()
                    applyMiniSizeAnchoredBottomRight(targetW, resizeAnchorRight, resizeAnchorBottom)
                    showMiniControlsTemporarily()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    btnMiniResizeHandle.parent?.requestDisallowInterceptTouchEvent(false)
                    true
                }
                else -> false
            }
        }
    }

    private fun isPipSupported(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    private fun isCurrentlyInPip(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
    }

    private fun buildPipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val clampedRatio = videoAspectRatio.coerceIn(MIN_PIP_ASPECT, MAX_PIP_ASPECT)
        val num = (clampedRatio * 1000.0).roundToInt().coerceAtLeast(1)
        val den = 1000
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(num, den))

        if (videoHostContainer.isLaidOut && videoHostContainer.width > 0 && videoHostContainer.height > 0) {
            val rect = Rect()
            if (videoHostContainer.getGlobalVisibleRect(rect)) {
                builder.setSourceRectHint(rect)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val canAutoEnter = !isTearingDown && session != null
            builder.setAutoEnterEnabled(canAutoEnter)
            builder.setSeamlessResizeEnabled(true)
        }

        val isMuted = session?.isMuted() ?: (!settings.enableAudio || !hostHasAudio)
        val iconRes = if (isMuted) R.drawable.ic_volume_off else R.drawable.ic_volume_on
        val label = getString(if (isMuted) R.string.stream_unmute else R.string.stream_mute)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            REQ_CODE_PIP_MUTE,
            Intent(ACTION_PIP_TOGGLE_MUTE).setPackage(packageName),
            flags
        )
        builder.setActions(
            listOf(RemoteAction(Icon.createWithResource(this, iconRes), label, label, pendingIntent))
        )

        return builder.build()
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isPipSupported() || isTearingDown || isFinishing) return
        val params = buildPipParams() ?: return
        try {
            setPictureInPictureParams(params)
        } catch (e: Exception) {
            LimeLog.warning("setPictureInPictureParams warning: ${e.message}")
        }
    }

    private fun enterMinimalOrPip() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isPipSupported() && !isTearingDown) {
            if (isMinimalMode) {
                exitMinimalMode()
            }
            val params = buildPipParams()
            if (params != null) {
                try {
                    isEnteringPip = true
                    controlBarContainer.visibility = View.GONE
                    txtStatsOverlay.visibility = View.GONE
                    val entered = enterPictureInPictureMode(params)
                    if (entered) {
                        return
                    }
                    isEnteringPip = false
                } catch (e: Exception) {
                    isEnteringPip = false
                    LimeLog.warning("enterPictureInPictureMode failed: ${e.message}")
                }
            }
            Toast.makeText(this, R.string.stream_pip_unavailable, Toast.LENGTH_SHORT).show()
        }
        enterMinimalMode()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Auto-enter system PiP on Home / app-switch on Android 8.0–11 (API 31+ uses setAutoEnterEnabled)
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.O until Build.VERSION_CODES.S &&
            isPipSupported() &&
            !isTearingDown &&
            session != null &&
            !isCurrentlyInPip()
        ) {
            enterMinimalOrPip()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isEnteringPip = false
        if (isInPictureInPictureMode) {
            isMinimalMode = false
            videoHostContainer.removeCallbacks(hideMiniControlsRunnable)
            controlBarContainer.visibility = View.GONE
            txtStatsOverlay.visibility = View.GONE
            minimalBackdrop.visibility = View.GONE
            miniBorderOverlay.visibility = View.GONE
            miniOverlayControls.visibility = View.GONE
            videoHostContainer.clipToOutline = false
            videoHostContainer.elevation = 0f
            videoHostContainer.translationX = 0f
            videoHostContainer.translationY = 0f
            videoHostContainer.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            streamView.setScaleMode(StreamView.ScaleMode.FIT)
        } else {
            // If user closed the PiP window (X), Activity is CREATED/stopped -> tear down cleanly
            if (lifecycle.currentState == Lifecycle.State.CREATED) {
                if (!isTearingDown) {
                    isTearingDown = true
                    stopPipeline()
                    releaseWifiLock()
                }
                return
            }
            // User expanded PiP back to fullscreen
            applyScaleMode(scaleMode, persist = false)
            txtStatsOverlay.visibility = if (statsVisible) View.VISIBLE else View.GONE
            enterImmersiveMode()
            updatePipParams()
        }
    }

    private fun registerPipReceiver() {
        if (pipReceiverRegistered) return
        ContextCompat.registerReceiver(
            this,
            pipActionReceiver,
            IntentFilter(ACTION_PIP_TOGGLE_MUTE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        pipReceiverRegistered = true
    }

    private fun unregisterPipReceiver() {
        if (!pipReceiverRegistered) return
        runCatching { unregisterReceiver(pipActionReceiver) }
        pipReceiverRegistered = false
    }

    private fun enterMinimalMode() {
        if (isMinimalMode) return
        isMinimalMode = true
        controlBarContainer.visibility = View.GONE
        txtStatsOverlay.visibility = View.GONE
        minimalBackdrop.visibility = View.VISIBLE
        miniBorderOverlay.visibility = View.VISIBLE
        videoHostContainer.clipToOutline = true
        videoHostContainer.elevation = 16f * resources.displayMetrics.density
        // Force FIT inside the exact-aspect mini container so there are no black bars
        streamView.setScaleMode(StreamView.ScaleMode.FIT)

        val rootW = streamRoot.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val rootH = streamRoot.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val density = resources.displayMetrics.density
        val marginPx = (16f * density).roundToInt()

        val defaultW = if (miniWidthPx > 0) {
            miniWidthPx
        } else {
            (rootW * 0.42f).roundToInt().coerceIn((180f * density).roundToInt(), (420f * density).roundToInt())
        }
        val (clampedW, clampedH) = clampMiniDimensions(defaultW, rootW, rootH)
        miniWidthPx = clampedW
        miniHeightPx = clampedH

        videoHostContainer.layoutParams = FrameLayout.LayoutParams(miniWidthPx, miniHeightPx, Gravity.TOP or Gravity.START)
        val initialX = if (miniX > 0f) miniX else (rootW - miniWidthPx - marginPx).toFloat()
        val initialY = if (miniY > 0f) miniY else (rootH - miniHeightPx - marginPx).toFloat()
        setMiniPositionClamped(initialX, initialY)
        videoHostContainer.invalidateOutline()
        showMiniControlsTemporarily()
    }

    private fun exitMinimalMode() {
        if (!isMinimalMode) return
        isMinimalMode = false
        videoHostContainer.removeCallbacks(hideMiniControlsRunnable)
        miniOverlayControls.visibility = View.GONE
        miniBorderOverlay.visibility = View.GONE
        minimalBackdrop.visibility = View.GONE
        videoHostContainer.clipToOutline = false
        videoHostContainer.elevation = 0f
        videoHostContainer.translationX = 0f
        videoHostContainer.translationY = 0f
        videoHostContainer.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
        videoHostContainer.invalidateOutline()
        applyScaleMode(scaleMode, persist = false)
        txtStatsOverlay.visibility = if (statsVisible) View.VISIBLE else View.GONE
        enterImmersiveMode()
    }

    private fun showMiniControlsTemporarily() {
        if (!isMinimalMode) return
        miniControlsVisible = true
        miniOverlayControls.visibility = View.VISIBLE
        videoHostContainer.removeCallbacks(hideMiniControlsRunnable)
        videoHostContainer.postDelayed(hideMiniControlsRunnable, MINI_CONTROLS_AUTO_HIDE_MS)
    }

    private fun clampMiniDimensions(requestedW: Int, rootW: Int, rootH: Int): Pair<Int, Int> {
        val density = resources.displayMetrics.density
        val aspect = videoAspectRatio.coerceIn(0.4, 3.0)
        val minW = (150f * density).roundToInt().coerceAtMost((rootW * 0.7f).roundToInt())
        val maxWByWidth = (rootW * 0.90f).roundToInt()
        val maxWByHeight = ((rootH * 0.85f) * aspect).roundToInt()
        val maxW = minOf(maxWByWidth, maxWByHeight).coerceAtLeast(minW)

        val w = requestedW.coerceIn(minW, maxW)
        val h = (w / aspect).roundToInt().coerceAtLeast(1)
        return w to h
    }

    private fun applyMiniSize(targetW: Int, anchorCenterX: Float, anchorCenterY: Float) {
        val rootW = streamRoot.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val rootH = streamRoot.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val (w, h) = clampMiniDimensions(targetW, rootW, rootH)
        if (w == miniWidthPx && h == miniHeightPx) return
        miniWidthPx = w
        miniHeightPx = h
        val lp = videoHostContainer.layoutParams as FrameLayout.LayoutParams
        lp.width = w
        lp.height = h
        videoHostContainer.layoutParams = lp
        videoHostContainer.invalidateOutline()
        setMiniPositionClamped(anchorCenterX - w / 2f, anchorCenterY - h / 2f)
    }

    private fun applyMiniSizeAnchoredBottomRight(targetW: Int, anchorRight: Float, anchorBottom: Float) {
        val rootW = streamRoot.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val rootH = streamRoot.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val (w, h) = clampMiniDimensions(targetW, rootW, rootH)
        if (w == miniWidthPx && h == miniHeightPx) return
        miniWidthPx = w
        miniHeightPx = h
        val lp = videoHostContainer.layoutParams as FrameLayout.LayoutParams
        lp.width = w
        lp.height = h
        videoHostContainer.layoutParams = lp
        videoHostContainer.invalidateOutline()
        setMiniPositionClamped(anchorRight - w, anchorBottom - h)
    }

    private fun setMiniPositionClamped(x: Float, y: Float) {
        val rootW = streamRoot.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val rootH = streamRoot.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val pad = 8f * resources.displayMetrics.density
        val maxX = (rootW - miniWidthPx - pad).coerceAtLeast(pad)
        val maxY = (rootH - miniHeightPx - pad).coerceAtLeast(pad)
        miniX = x.coerceIn(pad, maxX)
        miniY = y.coerceIn(pad, maxY)
        videoHostContainer.translationX = miniX
        videoHostContainer.translationY = miniY
    }

    private fun updateMinimalMetaText(width: Int, height: Int, fps: Int) {
        txtMinimalMeta.text = "$routeLabel • ${width}×${height} • ${fps} FPS"
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isMinimalMode) {
            streamRoot.post {
                if (isMinimalMode) {
                    applyMiniSize(miniWidthPx, miniX + miniWidthPx / 2f, miniY + miniHeightPx / 2f)
                }
            }
        }
    }

    private fun updateMuteButtonText(isMuted: Boolean) {
        btnMuteToggle.text = getString(if (isMuted) R.string.stream_unmute else R.string.stream_mute)
    }

    private fun applyScaleMode(mode: DisplayScaleMode, persist: Boolean) {
        scaleMode = mode
        if (!isMinimalMode) {
            streamView.setScaleMode(
                when (mode) {
                    DisplayScaleMode.FIT -> StreamView.ScaleMode.FIT
                    DisplayScaleMode.FILL -> StreamView.ScaleMode.FILL
                    DisplayScaleMode.STRETCH -> StreamView.ScaleMode.STRETCH
                }
            )
        }
        btnScaleMode.text = getString(
            when (mode) {
                DisplayScaleMode.FIT -> R.string.stream_scale_fit
                DisplayScaleMode.FILL -> R.string.stream_scale_fill
                DisplayScaleMode.STRETCH -> R.string.stream_scale_stretch
            }
        )
        if (persist) settingsStore.updateScaleMode(mode)
    }

    private fun setupBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isMinimalMode) {
                    exitMinimalMode()
                } else {
                    toggleControlBar()
                }
            }
        })
    }

    private fun toggleControlBar() {
        val show = controlBarContainer.visibility != View.VISIBLE
        controlBarContainer.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) {
            enterImmersiveMode()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestureInterceptor() {
        val topEdgePx = 48f * resources.displayMetrics.density
        val swipeThresholdPx = 56f * resources.displayMetrics.density

        // Local-only gestures: NEVER send touch coordinates or events to macOS
        streamRoot.setOnTouchListener { _, event ->
            if (isMinimalMode) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    edgeSwipeStartY = if (event.y <= topEdgePx) event.y else -1f
                    maxPointersInGesture = 1
                    gestureMovedSignificantly = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    maxPointersInGesture = maxOf(maxPointersInGesture, event.pointerCount)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (edgeSwipeStartY >= 0f && event.pointerCount == 1 && (event.y - edgeSwipeStartY) > swipeThresholdPx) {
                        edgeSwipeStartY = -1f
                        controlBarContainer.visibility = View.VISIBLE
                    }
                    if (event.historySize > 0 && abs(event.y - event.getHistoricalY(0)) > 16f) {
                        gestureMovedSignificantly = true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (maxPointersInGesture >= 3) {
                        toggleControlBar()
                    }
                    edgeSwipeStartY = -1f
                    maxPointersInGesture = 0
                }
                MotionEvent.ACTION_CANCEL -> {
                    edgeSwipeStartY = -1f
                    maxPointersInGesture = 0
                }
            }
            true
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        if (hostIp.isBlank()) {
            disconnectAndFinish()
            return
        }
        startPipeline(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Decoder handles surface sizing via MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT & StreamView layout
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        stopPipeline()
    }

    private fun startPipeline(holder: SurfaceHolder) {
        stopPipeline()
        isTearingDown = false

        val glRenderer = GlRendererProbe.getOrFetchAndInit(this)
        val dec = MediaCodecDecoderRenderer(
            this,
            settings.lowLatencyDecoder,
            CrashListener { err ->
                runOnUiThread {
                    if (!isTearingDown) {
                        Toast.makeText(this, "Decoder error: ${err.message}", Toast.LENGTH_LONG).show()
                        disconnectAndFinish()
                    }
                }
            },
            glRenderer
        )

        val formatConst = when {
            reqCodec.equals("hevc", true) && dec.isHevcSupported -> {
                reqCodec = "hevc"
                MediaCodecDecoderRenderer.VIDEO_FORMAT_H265
            }
            dec.isAvcSupported -> {
                reqCodec = "h264"
                MediaCodecDecoderRenderer.VIDEO_FORMAT_H264
            }
            dec.isHevcSupported -> {
                reqCodec = "hevc"
                MediaCodecDecoderRenderer.VIDEO_FORMAT_H265
            }
            else -> {
                Toast.makeText(this, getString(R.string.stream_error_no_decoder, reqCodec.uppercase()), Toast.LENGTH_LONG).show()
                disconnectAndFinish()
                return
            }
        }

        dec.setRenderTarget(holder.surface)
        dec.setOnFirstFrameRenderedListener {
            runOnUiThread {
                statusPill.visibility = View.GONE
            }
        }

        val err = dec.setup(formatConst, reqWidth, reqHeight, reqFps)
        if (err != 0) {
            dec.cleanup()
            Toast.makeText(this, getString(R.string.stream_error_no_decoder, reqCodec.uppercase()), Toast.LENGTH_LONG).show()
            disconnectAndFinish()
            return
        }
        dec.start()
        decoder = dec

        val audioEnabled = settings.enableAudio && hostHasAudio
        updateMuteButtonText(!audioEnabled)

        val newSession = AppleCastSession(
            hostIp = hostIp,
            videoPort = videoPort,
            audioPort = audioPort,
            controlPort = controlPort,
            width = reqWidth,
            height = reqHeight,
            fps = reqFps,
            bitrateMbps = settings.bitrateMbps,
            codecName = reqCodec,
            audioEnabled = audioEnabled,
            useOpusAudio = settings.useOpusAudio,
            isVpnRoute = routeLabel.equals("VPN", ignoreCase = true),
            decoder = dec,
            callback = object : AppleCastSession.Callback {
                override fun onStateChanged(state: AppleCastSession.State, message: String?) {
                    runOnUiThread {
                        if (isTearingDown) return@runOnUiThread
                        when (state) {
                            AppleCastSession.State.CONNECTING -> {
                                statusPill.visibility = View.VISIBLE
                                txtStreamStatus.text = getString(R.string.stream_connecting, hostName)
                            }
                            AppleCastSession.State.WAITING_ACK -> {
                                statusPill.visibility = View.VISIBLE
                                txtStreamStatus.text = getString(R.string.stream_waiting_ack)
                            }
                            AppleCastSession.State.STREAMING -> {
                                txtStreamStatus.text = getString(R.string.stream_waiting_keyframe)
                            }
                            AppleCastSession.State.ERROR -> {
                                Toast.makeText(this@AppleCastStreamActivity, message ?: "Stream error", Toast.LENGTH_LONG).show()
                                disconnectAndFinish()
                            }
                            AppleCastSession.State.DISCONNECTED -> {
                                if (!pausedForBackground && !isTearingDown && !isFinishing) {
                                    disconnectAndFinish()
                                }
                            }
                        }
                    }
                }

                override fun onHelloAck(width: Int, height: Int, fps: Int, codec: String) {
                    runOnUiThread {
                        if (width > 0 && height > 0) {
                            videoAspectRatio = width.toDouble() / height.toDouble()
                            streamView.setDesiredAspectRatio(videoAspectRatio)
                            updateMinimalMetaText(width, height, if (fps > 0) fps else reqFps)
                            updatePipParams()
                            if (isMinimalMode) {
                                applyMiniSize(miniWidthPx, miniX + miniWidthPx / 2f, miniY + miniHeightPx / 2f)
                            }
                        }
                    }
                }

                override fun onMetricsUpdated(metrics: AppleCastSession.LiveMetrics) {
                    runOnUiThread {
                        if (isTearingDown) return@runOnUiThread
                        if (isMinimalMode) {
                            updateMinimalMetaText(
                                metrics.videoWidth,
                                metrics.videoHeight,
                                metrics.renderedFps.roundToInt().takeIf { it > 0 } ?: reqFps
                            )
                        }
                        if (!statsVisible || isMinimalMode) return@runOnUiThread
                        val rttText = when {
                            metrics.rttMs >= 0 -> "${metrics.rttMs} ms"
                            initialRttMs >= 0 -> "$initialRttMs ms*"
                            else -> "—"
                        }
                        val fecText = if (metrics.fecEnabled) {
                            String.format(
                                java.util.Locale.US,
                                "RS-FEC %d%% (rec %d | loss %.1f%%)",
                                metrics.fecPercent,
                                metrics.fecRecoveredPackets,
                                metrics.lastLossPct
                            )
                        } else {
                            "RS-FEC off"
                        }
                        txtStatsOverlay.text = buildString {
                            append("$routeLabel • ${metrics.videoWidth}×${metrics.videoHeight} • ${reqCodec.uppercase()}\n")
                            append(String.format("FPS  rx %.1f / render %.1f\n", metrics.receivedFps, metrics.renderedFps))
                            append(String.format("Dec  %.1f ms (%s)\n", metrics.decodeTimeMs, metrics.decoderName.substringAfterLast('.')))
                            append(String.format("RTT  %s  |  BW %.2f Mbps\n", rttText, metrics.bitrateMbps))
                            append("$fecText\n")
                            append("Drop ${metrics.framesDropped} (q ${metrics.queueDropped}) | IDR ${metrics.idrRequestsSent}\n")
                            append("UDP buf ${metrics.receiveBufferKb} KB")
                        }
                    }
                }
            }
        )
        session = newSession
        newSession.start()
        updatePipParams()
    }

    private fun stopPipeline() {
        val s = session
        session = null
        if (s != null) {
            s.stop(sendBye = true)
        }
        val d = decoder
        decoder = null
        if (d != null) {
            d.cleanup()
        }
    }

    private fun disconnectAndFinish() {
        if (isTearingDown) return
        isTearingDown = true
        videoHostContainer.removeCallbacks(hideMiniControlsRunnable)
        stopPipeline()
        releaseWifiLock()
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_SKIP_AUTO_CONNECT, true)
        }
        startActivity(intent)
        finish()
    }

    override fun onResume() {
        super.onResume()
        if (!isCurrentlyInPip()) {
            enterImmersiveMode()
        }
        if (pausedForBackground && !isTearingDown) {
            pausedForBackground = false
            acquireLowLatencyWifiLock()
            if (surfaceReady && session == null && hostIp.isNotBlank()) {
                startPipeline(streamView.holder)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // Keep streaming seamlessly while floating in system Picture-in-Picture over other apps!
        if (isCurrentlyInPip() || isEnteringPip) {
            return
        }
        // On Android 12+ auto-enter PiP happens during pause transition; let onStop handle real backgrounding.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && isPipSupported() && !isTearingDown && !isFinishing) {
            return
        }
        if (!isTearingDown) {
            pausedForBackground = true
            stopPipeline()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isTearingDown) {
            pausedForBackground = true
            stopPipeline()
        }
        releaseWifiLock()
    }

    override fun onDestroy() {
        super.onDestroy()
        isTearingDown = true
        unregisterPipReceiver()
        videoHostContainer.removeCallbacks(hideMiniControlsRunnable)
        stopPipeline()
        releaseWifiLock()
    }

    @Suppress("DEPRECATION")
    private fun acquireLowLatencyWifiLock() {
        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "AppleCastLowLatencyLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            LimeLog.warning("WifiLock unavailable: ${e.message}")
        }
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
        wifiLock = null
    }

    companion object {
        private const val MINI_CONTROLS_AUTO_HIDE_MS = 3200L
        private const val ACTION_PIP_TOGGLE_MUTE = "com.applecast.receiver.ACTION_PIP_TOGGLE_MUTE"
        private const val REQ_CODE_PIP_MUTE = 1001
        private const val MIN_PIP_ASPECT = 0.42 // Android requires >= 1/2.39
        private const val MAX_PIP_ASPECT = 2.38 // Android requires <= 2.39/1

        const val EXTRA_HOST_ID = "host_id"
        const val EXTRA_HOST_NAME = "host_name"
        const val EXTRA_HOST_IP = "host_ip"
        const val EXTRA_ROUTE_LABEL = "route_label"
        const val EXTRA_HOST_WIDTH = "host_width"
        const val EXTRA_HOST_HEIGHT = "host_height"
        const val EXTRA_HOST_FPS = "host_fps"
        const val EXTRA_HOST_CODEC = "host_codec"
        const val EXTRA_VIDEO_PORT = "video_port"
        const val EXTRA_AUDIO_PORT = "audio_port"
        const val EXTRA_CONTROL_PORT = "control_port"
        const val EXTRA_HAS_AUDIO = "has_audio"
        const val EXTRA_INITIAL_RTT_MS = "initial_rtt_ms"
    }
}
