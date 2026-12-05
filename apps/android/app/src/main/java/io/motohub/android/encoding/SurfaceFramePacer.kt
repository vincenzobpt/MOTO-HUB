// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.encoding

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import io.motohub.android.session.ProjectionEventLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Decision returned by [FramePacerGate] for an incoming frame or scheduled flush tick. */
internal sealed interface FramePacerAction {
    /** Blit the latest latched frame to the encoder surface now. */
    data object DrawNow : FramePacerAction

    /** Coalesce into the latched texture and flush after [flushInMillis] if no newer draw runs first. */
    data class Coalesce(val flushInMillis: Long) : FramePacerAction

    /** No pending frame waiting to be flushed. */
    data object Idle : FramePacerAction
}

/**
 * Pure nanosecond pacing gate that limits how fast surface frames reach [AvcEncoder].
 *
 * Extracted from [SurfaceFramePacer] so pacing intervals, coalescing, and live cap changes from
 * [AdaptiveVideoController] can be verified in plain JVM tests without an EGL context.
 */
internal class FramePacerGate(private val maxFrameRate: Int) {
    private val safeMax = maxFrameRate.coerceAtLeast(1)
    private var frameCap = safeMax
    private var hasDrawn = false
    private var lastDrawnNanos = 0L
    private var hasPendingFrame = false

    @Synchronized
    fun currentFrameCap(): Int = frameCap

    @Synchronized
    fun setFrameCap(frameRate: Int) {
        frameCap = frameRate.coerceIn(1, safeMax)
    }

    @Synchronized
    fun onFrameAvailable(nowNanos: Long): FramePacerAction {
        val interval = intervalNanos()
        if (!hasDrawn || nowNanos - lastDrawnNanos >= interval) {
            hasDrawn = true
            lastDrawnNanos = nowNanos
            hasPendingFrame = false
            return FramePacerAction.DrawNow
        }
        hasPendingFrame = true
        val remainingNanos = (interval - (nowNanos - lastDrawnNanos)).coerceAtLeast(1L)
        return FramePacerAction.Coalesce(nanosToDelayMillis(remainingNanos))
    }

    @Synchronized
    fun onFlushTick(nowNanos: Long): FramePacerAction {
        if (!hasPendingFrame) return FramePacerAction.Idle
        val interval = intervalNanos()
        if (nowNanos - lastDrawnNanos >= interval) {
            lastDrawnNanos = nowNanos
            hasPendingFrame = false
            return FramePacerAction.DrawNow
        }
        val remainingNanos = (interval - (nowNanos - lastDrawnNanos)).coerceAtLeast(1L)
        return FramePacerAction.Coalesce(nanosToDelayMillis(remainingNanos))
    }

    private fun intervalNanos(): Long = NANOS_PER_SECOND / frameCap.coerceIn(1, safeMax)

    private fun nanosToDelayMillis(remainingNanos: Long): Long =
        ((remainingNanos + 999_999L) / 1_000_000L).coerceAtLeast(1L)

    companion object {
        private const val NANOS_PER_SECOND = 1_000_000_000L
    }
}

/**
 * Upstream GLES surface pacer for screen mirroring.
 *
 * Feeding [android.hardware.display.VirtualDisplay] straight into [AvcEncoder.inputSurface]
 * delivers frames at the phone display's refresh rate (60–120 Hz). On GOP streams
 * [AvcEncoder] cannot drop output P-frames without corrupting decode, and vendor encoders such as
 * `c2.mtk.avc.encoder` treat `KEY_FRAME_RATE` purely as a bitrate hint — so a 24 fps profile
 * actually burst at ~55–60 fps over Wi-Fi, and [AdaptiveVideoController]'s frame-rate cap had no
 * effect.
 *
 * Placing a [SurfaceTexture] + single-quad GLES20 blit in front of the encoder coalesces excess
 * display frames before encoding and honours live [setFrameCap] updates for both GOP and
 * all-intra mirroring. Idle repeats are left to `KEY_REPEAT_PREVIOUS_FRAME_AFTER` on the codec.
 */
class SurfaceFramePacer(
    private val outputSurface: Surface,
    private val width: Int,
    private val height: Int,
    maxFrameRate: Int,
    private val log: (String) -> Unit = { ProjectionEventLog.record("ENCODER", it) }
) {
    private val gate = FramePacerGate(maxFrameRate)
    private val released = AtomicBoolean(false)
    private val thread = HandlerThread("MotoHubMirrorPacer")
    private lateinit var handler: Handler

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglWindowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var textureId = 0
    private var aPosition = 0
    private var aTexCoord = 0
    private var uTexMatrix = 0
    private val texMatrix = FloatArray(16)

    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private var flushScheduled = false
    private var framesIn = 0L
    private var framesDrawn = 0L
    private var framesCoalesced = 0L

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                    1f, -1f, 1f, 0f,
                    -1f, 1f, 0f, 1f,
                    1f, 1f, 1f, 1f
                )
            )
            position(0)
        }

    private val flushPending = Runnable {
        flushScheduled = false
        if (released.get()) return@Runnable
        when (val action = gate.onFlushTick(System.nanoTime())) {
            FramePacerAction.DrawNow -> drawLatchedFrame()
            is FramePacerAction.Coalesce -> scheduleFlush(action.flushInMillis)
            FramePacerAction.Idle -> Unit
        }
    }

    /**
     * Initializes EGL/GLES and returns the [Surface] to hand to `VirtualDisplay`, or null if EGL
     * setup failed (in which case the caller can fall back to the encoder surface directly).
     */
    fun start(): Surface? {
        if (released.get()) return null
        thread.start()
        handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        var createdSurface: Surface? = null
        handler.post {
            try {
                initEgl()
                initGl()
                val st = SurfaceTexture(textureId).apply {
                    setDefaultBufferSize(width, height)
                    setOnFrameAvailableListener({ handler.post(::onFrameAvailable) }, handler)
                }
                surfaceTexture = st
                createdSurface = Surface(st).also { inputSurface = it }
                log(
                    "Mirroring surface frame pacer ready (${width}x$height, " +
                        "cap=${gate.currentFrameCap()}fps)."
                )
            } catch (failure: Throwable) {
                log("Mirroring surface frame pacer init failed: ${failure.message}")
                cleanupOnGlThread()
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(START_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            log("Mirroring surface frame pacer timed out during EGL init.")
            release()
            return null
        }
        return createdSurface
    }

    /** Updates the live upstream frame cap (invoked by [AvcEncoder.setFrameCapListener]). */
    fun setFrameCap(frameRate: Int) {
        gate.setFrameCap(frameRate)
    }

    /**
     * Releases the [SurfaceTexture], EGL window surface, and GL thread.
     * Call after releasing `VirtualDisplay` and before stopping [AvcEncoder] so the underlying
     * encoder surface is still valid while EGL detaches from it.
     */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        if (!::handler.isInitialized) return
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                handler.removeCallbacks(flushPending)
                flushScheduled = false
                if (framesIn > 0L || framesDrawn > 0L) {
                    log(
                        "Stopped mirroring surface frame pacer: in=$framesIn " +
                            "drawn=$framesDrawn coalesced=$framesCoalesced " +
                            "(cap=${gate.currentFrameCap()}fps)."
                    )
                }
                cleanupOnGlThread()
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            latch.await(RELEASE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
        thread.quitSafely()
    }

    private fun onFrameAvailable() {
        if (released.get()) return
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
        } catch (_: Throwable) {
            return
        }
        framesIn++
        when (val action = gate.onFrameAvailable(System.nanoTime())) {
            FramePacerAction.DrawNow -> {
                if (flushScheduled) {
                    handler.removeCallbacks(flushPending)
                    flushScheduled = false
                }
                drawLatchedFrame()
            }
            is FramePacerAction.Coalesce -> {
                framesCoalesced++
                scheduleFlush(action.flushInMillis)
            }
            FramePacerAction.Idle -> Unit
        }
    }

    private fun scheduleFlush(delayMillis: Long) {
        if (flushScheduled || released.get()) return
        flushScheduled = true
        handler.postDelayed(flushPending, delayMillis)
    }

    private fun drawLatchedFrame() {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglWindowSurface == EGL14.EGL_NO_SURFACE) return
        if (!EGL14.eglMakeCurrent(eglDisplay, eglWindowSurface, eglWindowSurface, eglContext)) return
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)

        quad.position(0)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aPosition)
        quad.position(2)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglWindowSurface, System.nanoTime())
        if (EGL14.eglSwapBuffers(eglDisplay, eglWindowSurface)) {
            framesDrawn++
        }
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }
        val configAttributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val configCount = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, configAttributes, 0, configs, 0, 1, configCount, 0)) {
            "eglChooseConfig failed"
        }
        val eglConfig = checkNotNull(configs[0]) { "No matching EGLConfig" }
        eglContext = EGL14.eglCreateContext(
            eglDisplay,
            eglConfig,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        eglWindowSurface = EGL14.eglCreateWindowSurface(
            eglDisplay,
            eglConfig,
            outputSurface,
            intArrayOf(EGL14.EGL_NONE),
            0
        )
        check(eglWindowSurface != EGL14.EGL_NO_SURFACE) {
            "eglCreateWindowSurface failed: ${EGL14.eglGetError()}"
        }
        check(EGL14.eglMakeCurrent(eglDisplay, eglWindowSurface, eglWindowSurface, eglContext)) {
            "eglMakeCurrent failed"
        }
    }

    private fun initGl() {
        val vertexShader = """
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """.trimIndent()
        val fragmentShader = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() { gl_FragColor = texture2D(sTexture, vTexCoord); }
        """.trimIndent()
        program = linkProgram(vertexShader, fragmentShader)
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        Matrix.setIdentityM(texMatrix, 0)

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
    }

    private fun linkProgram(vertexSource: String, fragmentSource: String): Int {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        return GLES20.glCreateProgram().also { result ->
            GLES20.glAttachShader(result, vertex)
            GLES20.glAttachShader(result, fragment)
            GLES20.glLinkProgram(result)
            val status = IntArray(1)
            GLES20.glGetProgramiv(result, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) { GLES20.glGetProgramInfoLog(result) }
            GLES20.glDeleteShader(vertex)
            GLES20.glDeleteShader(fragment)
        }
    }

    private fun compileShader(type: Int, source: String): Int = GLES20.glCreateShader(type).also { shader ->
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { GLES20.glGetShaderInfoLog(shader) }
    }

    private fun cleanupOnGlThread() {
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        if (textureId != 0) {
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(textureId), 0) }
            textureId = 0
        }
        if (program != 0) {
            runCatching { GLES20.glDeleteProgram(program) }
            program = 0
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
            }
            if (eglWindowSurface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, eglWindowSurface) }
                eglWindowSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            runCatching { EGL14.eglTerminate(eglDisplay) }
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    companion object {
        private const val START_TIMEOUT_MS = 2_000L
        private const val RELEASE_TIMEOUT_MS = 1_000L
    }
}