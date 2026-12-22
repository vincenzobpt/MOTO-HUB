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
import android.os.Looper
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

/** Outcome of recording a GLES draw failure in [DrawFailureTracker]. */
internal enum class DrawFailureOutcome {
    /** First failure in a streak: log once so the issue is visible without flooding logs. */
    LOG_FIRST_FAILURE,

    /** Intermediate consecutive failure below the fallback threshold. */
    CONTINUE,

    /** Reached [DrawFailureTracker.maxConsecutiveFailures]: fall back to direct encoder surface. */
    FALLBACK_TO_DIRECT,

    /** Fallback was already triggered; ignore further draw errors during teardown. */
    ALREADY_TRIGGERED
}

/**
 * Tracks consecutive EGL/GLES draw failures so an abandoned encoder surface or misbehaving GPU
 * driver triggers a clean fallback to the direct encoder surface instead of silently freezing the
 * dashboard or ending the mirroring session.
 */
internal class DrawFailureTracker(
    val maxConsecutiveFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES
) {
    private var consecutiveFailures = 0
    private var fallbackReported = false

    fun onSuccess() {
        consecutiveFailures = 0
    }

    fun onFailure(): DrawFailureOutcome {
        if (fallbackReported) return DrawFailureOutcome.ALREADY_TRIGGERED
        consecutiveFailures++
        return when {
            consecutiveFailures >= maxConsecutiveFailures -> {
                fallbackReported = true
                DrawFailureOutcome.FALLBACK_TO_DIRECT
            }
            consecutiveFailures == 1 -> DrawFailureOutcome.LOG_FIRST_FAILURE
            else -> DrawFailureOutcome.CONTINUE
        }
    }

    fun consecutiveFailures(): Int = consecutiveFailures

    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 5
    }
}

/**
 * Tracks whether the pacer has rendered at least one frame to the encoder surface so a setup that
 * succeeds without ever delivering a frame falls back to the direct encoder surface instead of
 * leaving the dashboard black.
 */
internal class FirstFrameWatchdog {
    private var firstFrameDrawn = false
    private var timedOut = false

    /** Records a successfully swapped frame; returns true only for the very first frame. */
    @Synchronized
    fun onFrameDrawn(): Boolean {
        if (firstFrameDrawn) return false
        firstFrameDrawn = true
        return true
    }

    /** Returns true iff no frame has been drawn yet and this is the first timeout firing. */
    @Synchronized
    fun onTimeout(): Boolean {
        if (firstFrameDrawn || timedOut) return false
        timedOut = true
        return true
    }

    @Synchronized
    fun hasFirstFrame(): Boolean = firstFrameDrawn

    @Synchronized
    fun hasTimedOut(): Boolean = timedOut
}

/**
 * Pure nanosecond pacing gate that limits how fast surface frames reach [AvcEncoder].
 *
 * Extracted from [SurfaceFramePacer] so pacing intervals, coalescing, slot alignment, and live
 * cap changes from [AdaptiveVideoController] can be verified in plain JVM tests without EGL.
 */
internal class FramePacerGate(private val maxFrameRate: Int) {
    private val safeMax = maxFrameRate.coerceAtLeast(1)
    private var frameCap = safeMax
    private var hasDrawn = false
    private var lastSlotNanos = 0L
    private var nextSlotNanos = 0L
    private var hasPendingFrame = false
    private var dropped = 0L

    @Synchronized
    fun currentFrameCap(): Int = frameCap

    @Synchronized
    fun droppedFrames(): Long = dropped

    @Synchronized
    fun setFrameCap(frameRate: Int) {
        val clamped = frameRate.coerceIn(1, safeMax)
        if (clamped == frameCap) return
        frameCap = clamped
        if (hasDrawn) {
            nextSlotNanos = lastSlotNanos + intervalNanos()
        }
    }

    @Synchronized
    fun onFrameAvailable(nowNanos: Long): FramePacerAction {
        val interval = intervalNanos()
        if (!hasDrawn || nowNanos >= nextSlotNanos) {
            if (hasPendingFrame) {
                dropped++
                hasPendingFrame = false
            }
            advanceSlot(nowNanos, interval)
            return FramePacerAction.DrawNow
        }
        if (hasPendingFrame) {
            dropped++
        }
        hasPendingFrame = true
        val remainingNanos = (nextSlotNanos - nowNanos).coerceAtLeast(1L)
        return FramePacerAction.Coalesce(nanosToDelayMillis(remainingNanos))
    }

    @Synchronized
    fun onFlushTick(nowNanos: Long): FramePacerAction {
        if (!hasPendingFrame) return FramePacerAction.Idle
        val interval = intervalNanos()
        if (nowNanos >= nextSlotNanos) {
            hasPendingFrame = false
            advanceSlot(nowNanos, interval)
            return FramePacerAction.DrawNow
        }
        val remainingNanos = (nextSlotNanos - nowNanos).coerceAtLeast(1L)
        return FramePacerAction.Coalesce(nanosToDelayMillis(remainingNanos))
    }

    /**
     * Advances the pacing slot from [nextSlotNanos] rather than restarting from `nowNanos`, so
     * non-integer refresh ratios (e.g. 60 Hz capped to 24 fps = 2.5 frames/slot) hold the exact
     * target cadence instead of drifting down to 20 fps. Re-anchors to `nowNanos` after an idle
     * gap longer than one full interval so stale slots never cause a catch-up burst.
     */
    private fun advanceSlot(nowNanos: Long, interval: Long) {
        if (!hasDrawn) {
            hasDrawn = true
            lastSlotNanos = nowNanos
            nextSlotNanos = nowNanos + interval
            return
        }
        val advanced = nextSlotNanos + interval
        if (advanced <= nowNanos) {
            lastSlotNanos = nowNanos
            nextSlotNanos = nowNanos + interval
        } else {
            lastSlotNanos = nextSlotNanos
            nextSlotNanos = advanced
        }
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
 * `KEY_MAX_FPS_TO_ENCODER` caps initial input rate at the profile ceiling, but cannot be adjusted
 * dynamically below the profile rate while the codec is running, and GOP mirroring cannot drop
 * encoded P-frames downstream without corrupting decode.
 *
 * Placing a [SurfaceTexture] + single-quad GLES20 blit in front of the encoder coalesces excess
 * display frames before encoding and honours live [setFrameCap] updates (Power mode, thermal
 * throttling, link backoff) for both GOP and all-intra mirroring. Idle repeats remain handled by
 * `KEY_REPEAT_PREVIOUS_FRAME_AFTER` on the codec.
 *
 * If EGL setup fails or times out, no first frame renders within [firstFrameTimeoutMillis], or
 * drawing fails repeatedly, the pacer signals [onFallbackToDirect] so the session switches back to
 * the direct encoder surface instead of showing a black dashboard or dropping the session.
 */
class SurfaceFramePacer(
    private val outputSurface: Surface,
    private val width: Int,
    private val height: Int,
    maxFrameRate: Int,
    private val firstFrameTimeoutMillis: Long = FIRST_FRAME_TIMEOUT_MS,
    private val log: (String) -> Unit = { ProjectionEventLog.record("ENCODER", it) },
    private val logWarning: (String) -> Unit = { ProjectionEventLog.warning("ENCODER", it) },
    private val onFallbackToDirect: (String) -> Unit = {}
) {
    private enum class LifecycleState {
        IDLE,
        STARTING,
        RUNNING,
        RELEASING,
        RELEASED
    }

    private val gate = FramePacerGate(maxFrameRate)
    private val drawFailureTracker = DrawFailureTracker()
    private val firstFrameWatchdog = FirstFrameWatchdog()
    private val released = AtomicBoolean(false)
    private val initStarted = AtomicBoolean(false)
    private val fallbackTriggered = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private var lifecycleState = LifecycleState.IDLE
    private val releaseCallbacks = ArrayDeque<() -> Unit>()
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

    private val firstFrameWatchdogRunnable = Runnable {
        if (released.get()) return@Runnable
        if (!firstFrameWatchdog.onTimeout()) return@Runnable
        triggerFallback(
            "no frames rendered within ${firstFrameTimeoutMillis}ms (in=$framesIn, drawn=$framesDrawn)"
        )
    }

    /**
     * Initializes EGL/GLES and returns the [Surface] to hand to `VirtualDisplay` / Shizuku mirror,
     * or null if EGL setup failed, timed out, or [release] ran concurrently (in which case the
     * caller can safely fall back to the encoder surface directly without racing a queued
     * `eglCreateWindowSurface`).
     */
    fun start(): Surface? {
        synchronized(lifecycleLock) {
            if (released.get() || lifecycleState != LifecycleState.IDLE) return null
            thread.start()
            handler = Handler(thread.looper)
            lifecycleState = LifecycleState.STARTING
        }
        val latch = CountDownLatch(1)
        var createdSurface: Surface? = null
        val initRunnable = Runnable {
            if (released.get() || !initStarted.compareAndSet(false, true)) {
                latch.countDown()
                return@Runnable
            }
            try {
                initEgl()
                if (released.get()) {
                    cleanupOnGlThread()
                    return@Runnable
                }
                initGl()
                if (released.get()) {
                    cleanupOnGlThread()
                    return@Runnable
                }
                val st = SurfaceTexture(textureId).apply {
                    setDefaultBufferSize(width, height)
                    setOnFrameAvailableListener({ handler.post(::onFrameAvailable) }, handler)
                }
                surfaceTexture = st
                createdSurface = Surface(st).also { inputSurface = it }
                // The first-frame watchdog is armed in onCaptureAttached(), not here: a cold Shizuku
                // bind can take longer than the timeout, and a fallback fired mid-setup would open a
                // second ScreenOffMirror next to the one still being created.
                log(
                    "Mirroring surface frame pacer ready (${width}x$height, " +
                        "cap=${gate.currentFrameCap()}fps)."
                )
            } catch (failure: Throwable) {
                logWarning("Mirroring surface frame pacer init failed: ${failure.message}")
                cleanupOnGlThread()
            } finally {
                latch.countDown()
            }
        }
        handler.post(initRunnable)
        if (!latch.await(START_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            released.set(true)
            handler.removeCallbacks(initRunnable)
            if (initStarted.compareAndSet(false, true)) {
                logWarning("Mirroring surface frame pacer timed out before EGL init started.")
                finishReleaseOnGlThread()
                return null
            }
            logWarning("Mirroring surface frame pacer timed out during EGL init; waiting for cleanup.")
            latch.await(RELEASE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            release()
            return null
        }
        val readySurface = synchronized(lifecycleLock) {
            if (released.get() || lifecycleState != LifecycleState.STARTING || createdSurface == null) {
                null
            } else {
                lifecycleState = LifecycleState.RUNNING
                createdSurface
            }
        }
        if (readySurface == null) {
            release()
            return null
        }
        return readySurface
    }

    /**
     * Arms the first-frame watchdog once the capture display (`VirtualDisplay` or Shizuku
     * mirror) is attached, so slow display setup neither shortens the first-frame budget nor
     * lets the fallback run while the capture is still being created.
     */
    fun onCaptureAttached() {
        if (released.get() || firstFrameWatchdog.hasFirstFrame()) return
        val canPost = synchronized(lifecycleLock) {
            !released.get() && lifecycleState == LifecycleState.RUNNING
        }
        if (!canPost) return
        handler.post {
            if (!released.get() && !firstFrameWatchdog.hasFirstFrame()) {
                scheduleFirstFrameWatchdogOnGlThread()
            }
        }
    }

    /** Updates the live upstream frame cap (invoked by [AvcEncoder.setFrameCapListener]). */
    fun setFrameCap(frameRate: Int) {
        gate.setFrameCap(frameRate)
    }

    /**
     * Releases the [SurfaceTexture], EGL window surface, and GL thread.
     *
     * When [onComplete] is provided, cleanup runs asynchronously on the GL thread without blocking
     * the caller (important when called from main-thread service lifecycle callbacks) and invokes
     * [onComplete] once EGL has detached from [outputSurface], preserving the teardown order
     * before [AvcEncoder.stop] or direct-surface reattach. Concurrent callers during an active
     * release are queued and notified once GL cleanup actually finishes.
     */
    fun release(onComplete: (() -> Unit)? = null) {
        val waitLatch = if (onComplete == null && Looper.myLooper() != Looper.getMainLooper()) {
            CountDownLatch(1)
        } else {
            null
        }
        val callback: (() -> Unit)? = when {
            onComplete != null -> onComplete
            waitLatch != null -> ({ waitLatch.countDown() })
            else -> null
        }

        val shouldPostCleanup: Boolean
        val runImmediately: Boolean
        synchronized(lifecycleLock) {
            released.set(true)
            when (lifecycleState) {
                LifecycleState.IDLE -> {
                    lifecycleState = LifecycleState.RELEASED
                    shouldPostCleanup = false
                    runImmediately = true
                }
                LifecycleState.RELEASED -> {
                    shouldPostCleanup = false
                    runImmediately = true
                }
                LifecycleState.RELEASING -> {
                    if (callback != null) releaseCallbacks.addLast(callback)
                    shouldPostCleanup = false
                    runImmediately = false
                }
                LifecycleState.STARTING,
                LifecycleState.RUNNING -> {
                    lifecycleState = LifecycleState.RELEASING
                    if (callback != null) releaseCallbacks.addLast(callback)
                    shouldPostCleanup = true
                    runImmediately = false
                }
            }
        }

        if (runImmediately) {
            callback?.invoke()
            return
        }

        if (shouldPostCleanup) {
            val posted = handler.post {
                try {
                    handler.removeCallbacks(firstFrameWatchdogRunnable)
                    handler.removeCallbacks(flushPending)
                    flushScheduled = false
                    if (framesIn > 0L || framesDrawn > 0L) {
                        val framesDropped = (framesIn - framesDrawn).coerceAtLeast(0L)
                        log(
                            "Stopped mirroring surface frame pacer: in=$framesIn " +
                                "drawn=$framesDrawn dropped=$framesDropped " +
                                "(cap=${gate.currentFrameCap()}fps)."
                        )
                    }
                    cleanupOnGlThread()
                } finally {
                    finishReleaseOnGlThread()
                }
            }
            if (!posted) {
                finishReleaseOnGlThread()
            }
        }

        waitLatch?.await(RELEASE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun finishReleaseOnGlThread() {
        val callbacks: List<() -> Unit>
        synchronized(lifecycleLock) {
            lifecycleState = LifecycleState.RELEASED
            callbacks = releaseCallbacks.toList()
            releaseCallbacks.clear()
        }
        thread.quitSafely()
        callbacks.forEach { it() }
    }

    private fun scheduleFirstFrameWatchdogOnGlThread() {
        if (released.get() || firstFrameWatchdog.hasFirstFrame() || firstFrameTimeoutMillis <= 0L) return
        handler.removeCallbacks(firstFrameWatchdogRunnable)
        handler.postDelayed(firstFrameWatchdogRunnable, firstFrameTimeoutMillis)
    }

    private fun onFrameAvailable() {
        if (released.get()) return
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
        } catch (failure: Throwable) {
            recordDrawFailure("updateTexImage failed: ${failure.message}")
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
        if (released.get()) return
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglWindowSurface == EGL14.EGL_NO_SURFACE) return
        if (!EGL14.eglMakeCurrent(eglDisplay, eglWindowSurface, eglWindowSurface, eglContext)) {
            recordDrawFailure("eglMakeCurrent failed (0x${Integer.toHexString(EGL14.eglGetError())})")
            return
        }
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
            drawFailureTracker.onSuccess()
            if (firstFrameWatchdog.onFrameDrawn()) {
                handler.removeCallbacks(firstFrameWatchdogRunnable)
            }
        } else {
            recordDrawFailure("eglSwapBuffers failed (0x${Integer.toHexString(EGL14.eglGetError())})")
        }
    }

    private fun recordDrawFailure(detail: String) {
        if (released.get()) return
        when (drawFailureTracker.onFailure()) {
            DrawFailureOutcome.LOG_FIRST_FAILURE ->
                logWarning(
                    "Mirroring surface frame pacer draw failed ($detail); " +
                        "falling back to direct encoder surface after " +
                        "${drawFailureTracker.maxConsecutiveFailures} consecutive failures."
                )
            DrawFailureOutcome.CONTINUE,
            DrawFailureOutcome.ALREADY_TRIGGERED -> Unit
            DrawFailureOutcome.FALLBACK_TO_DIRECT -> {
                triggerFallback(
                    "after ${drawFailureTracker.consecutiveFailures()} consecutive draw failures ($detail)"
                )
            }
        }
    }

    private fun triggerFallback(reason: String) {
        if (released.get() || !fallbackTriggered.compareAndSet(false, true)) return
        if (::handler.isInitialized) {
            handler.removeCallbacks(firstFrameWatchdogRunnable)
            handler.removeCallbacks(flushPending)
        }
        flushScheduled = false
        logWarning("Mirroring surface frame pacer falling back to direct encoder surface ($reason).")
        onFallbackToDirect(reason)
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
        check(!released.get()) { "pacer released before eglCreateWindowSurface" }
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
        const val FIRST_FRAME_TIMEOUT_MS = 4_000L
    }
}
