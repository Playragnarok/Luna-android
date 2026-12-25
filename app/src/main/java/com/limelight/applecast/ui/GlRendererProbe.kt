package com.limelight.applecast.ui

import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import com.limelight.LimeLog
import com.limelight.binding.video.MediaCodecHelper
import com.limelight.preferences.GlPreferences

/**
 * Fetches GL_RENDERER offscreen via EGL14 pbuffer (no visible GLSurfaceView flash)
 * and initializes Artemis's MediaCodecHelper with GPU/SoC quirk tables.
 */
object GlRendererProbe {
    @Volatile
    private var cachedRenderer: String = ""

    fun getOrFetchAndInit(context: Context): String {
        val appContext = context.applicationContext
        val glPrefs = GlPreferences.readPreferences(appContext)
        val renderer = if (glPrefs.savedFingerprint == Build.FINGERPRINT && !glPrefs.glRenderer.isNullOrBlank()) {
            glPrefs.glRenderer
        } else {
            val probed = probeGlRendererOffscreen()
            if (probed.isNotBlank()) {
                glPrefs.glRenderer = probed
                glPrefs.savedFingerprint = Build.FINGERPRINT
                glPrefs.writePreferences()
            }
            probed
        }

        cachedRenderer = renderer
        runCatching {
            MediaCodecHelper.initialize(appContext, renderer)
        }.onFailure {
            LimeLog.warning("MediaCodecHelper init warning: ${it.message}")
        }
        return renderer
    }

    fun getCachedRenderer(): String = cachedRenderer

    private fun probeGlRendererOffscreen(): String {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        return try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return ""
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return ""

            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] == 0) {
                return ""
            }

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (context == EGL14.EGL_NO_CONTEXT) return ""

            val surfAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            surface = EGL14.eglCreatePbufferSurface(display, configs[0], surfAttribs, 0)
            if (surface == EGL14.EGL_NO_SURFACE) return ""

            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return ""
            val str = GLES20.glGetString(GLES20.GL_RENDERER) ?: ""
            LimeLog.info("Probed GL_RENDERER offscreen: $str")
            str
        } catch (e: Exception) {
            LimeLog.warning("Offscreen GL probe failed: ${e.message}")
            ""
        } finally {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
        }
    }
}
