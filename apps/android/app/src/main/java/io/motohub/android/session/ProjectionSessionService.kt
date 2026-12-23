// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.session

import android.app.Activity
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.motohub.android.MainActivity
import io.motohub.android.R
import io.motohub.android.encoding.AdaptiveVideoController
import io.motohub.android.encoding.AdaptiveVideoPolicy
import io.motohub.android.encoding.AvcEncoder
import io.motohub.android.encoding.EncoderProfile
import io.motohub.android.encoding.JpegDisplaySource
import io.motohub.android.encoding.SurfaceFramePacer
import io.motohub.android.encoding.VideoDeliveryProbe
import io.motohub.android.encoding.VideoBackpressureGuard
import io.motohub.android.androidauto.DisplayGeometry
import io.motohub.android.androidauto.TBoxDisplayGeometryStore
import io.motohub.android.feature.settings.MotoHubSettings
import io.motohub.android.i18n.MotoHubStrings
import io.motohub.android.shizuku.ScreenOffMirror
import io.motohub.android.tbox.TBoxEvent
import io.motohub.android.tbox.TBoxLink
import io.motohub.android.tbox.TBoxLinkResolver
import io.motohub.android.tbox.TBoxModelProfile
import io.motohub.android.tbox.TBoxWifiDirectConnector
import io.motohub.android.tbox.TBoxWireLadder
import io.motohub.android.tbox.TBoxTransportFamily
import io.motohub.android.tbox.ProfileOverride
import io.motohub.android.tbox.TBoxCapabilityStore
import io.motohub.android.tbox.TBoxNetworkEvent
import io.motohub.android.tbox.SelectingTBoxTransport
import io.motohub.android.tbox.TBoxSessionHandle
import io.motohub.android.tbox.tBoxFailureOwnedByHandshake
import io.motohub.android.tbox.TBoxSessionRegistry
import io.motohub.android.tbox.TBoxStreamingLocks
import io.motohub.android.tbox.TBoxVideoAreaSource
import io.motohub.android.tbox.negotiateVideoConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Foreground owner of the Android grant, AVC encoder and active T-Box session. */
class ProjectionSessionService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var mediaProjection: MediaProjection? = null
    /** With the phone's screen off: the copy of the phone's screen Shizuku draws, in place of [virtualDisplay]. */
    @Volatile private var shizukuMirror: AutoCloseable? = null
    /** This session runs with the phone's screen off, through Shizuku, and has no screen-sharing consent. */
    @Volatile private var screenOff = false
    private var shizukuRecoveryJob: Job? = null
    private var virtualDisplay: VirtualDisplay? = null
    private val captureLifecycleLock = Any()
    private val pacerFallbackActive = AtomicBoolean(false)
    @Volatile private var framePacer: SurfaceFramePacer? = null
    @Volatile private var encoder: AvcEncoder? = null
    /** Set only on the JPEG-stills path; null for every dash that receives video. */
    private var jpegSource: JpegDisplaySource? = null
    private val adaptiveVideoController = AdaptiveVideoController(this, ::log)
    private var adaptiveJob: Job? = null
    private val streamingLocks = TBoxStreamingLocks(this, "Mirroring")
    private var tBoxHandle: TBoxSessionHandle? = null
    private var transportEventsJob: Job? = null
    private var networkEventsJob: Job? = null
    private var p2pGroupWatcher: AutoCloseable? = null
    private var handleCleanupJob: Job? = null
    private var recoveryJob: Job? = null
    /** A recovery cleared the session and kept or built a link that no install has taken over yet. */
    @Volatile private var recoveryKeptLink = false
    private val recoveryRequested = AtomicBoolean(false)
    /**
     * True while the EasyConn handshake below is running.
     *
     * Same window as Android Auto's and the Ride Dashboard's: observeActiveSession() installs the
     * transport-event collector before the first handshake and the encoder is built after it, so a
     * Stopped/FatalError produced BY that handshake reached handleRecoverableFailure - which with
     * auto-recovery off calls fail() and beats this mode's own, far more useful diagnosis to the
     * log, and with it on starts a whole recovery loop against a session that never opened.
     * See [tBoxFailureOwnedByHandshake].
     */
    private val handshakeInFlight = AtomicBoolean(false)
    private val handshakeLinkLostReason = AtomicReference<String?>(null)
    private val transportUnavailable = AtomicBoolean(false)
    /** One place for both verdicts, so the accept and reject arms cannot drift apart. */
    private fun publishDeliveryVerdict(
        verdict: VideoDeliveryProbe.Verdict,
        handle: TBoxSessionHandle,
        profile: TBoxModelProfile
    ) = DashboardDeliveryMonitor.publish(
        verdict = verdict,
        ssid = handle.motorcycle.ssid,
        rejected = deliveryProbe.rejectedCount(),
        accepted = deliveryProbe.acceptedCount(),
        profileKey = profile.key
    )

    @Volatile
    private var backpressureGuard = VideoBackpressureGuard()
    private val recoveryLoopGuard = RecoveryLoopGuard()
    @Volatile
    private var hasReachedStreaming = false
    /** Whether this dash is taking the stream at all, as opposed to whether the link is alive. */
    @Volatile
    private var deliveryProbe = VideoDeliveryProbe()
    private val videoStreamStartRequested = AtomicBoolean(false)
    private val recoveryStreamGate = RecoveryStreamGate()
    /** Waits for late video on a session a recovery left open but silent, to withdraw its notice. */
    private var silentDashWatchJob: Job? = null
    /**
     * Guards [startCapture] against duplicate concurrent starts. [mediaProjection] is
     * only assigned near the end of [startCapture] (after the T-Box handshake, which can
     * take up to [VIDEO_AREA_TIMEOUT_MS]), so it cannot be used as the reentrancy
     * guard: a second `onStartCommand` before the first finishes would otherwise pass the
     * old "mediaProjection != null" check and race a second encoder/VirtualDisplay into
     * existence, leaking the first one.
     */
    private val capturing = AtomicBoolean(false)
    private val framesAccepted = AtomicLong(0)
    private val frameLogThrottle = FrameLogThrottle()
    private val capabilityStore by lazy { TBoxCapabilityStore(this) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var displayDimmer: PhoneDisplayDimmer
    @Volatile
    private var stopping = false

    private val autoDimRunnable = Runnable {
        if (!stopping && mediaProjection != null && !screenOff && PhoneDisplayDimPreferences.isEnabled(this)) {
            setDisplayDimmed(true)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopSession(
                stopProjection = false,
                reason = "Android revoked screen sharing."
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSession(stopProjection = true, reason = "Streaming stopped by the user.")
                return START_NOT_STICKY
            }
            ACTION_DIM_DISPLAY -> {
                // With the phone's screen off there is nothing to dim, and a brightness change would light the panel.
                if (screenOff && capturing.get()) return START_NOT_STICKY
                if (mediaProjection != null) setDisplayDimmed(true) else stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_RESTORE_DISPLAY -> {
                if (screenOff && capturing.get()) return START_NOT_STICKY
                setDisplayDimmed(false)
                if (mediaProjection == null) stopSelf(startId)
                return START_NOT_STICKY
            }
        }

        // A second start while one runs keeps the first one's mode: startCapture ignores it anyway.
        if (!capturing.get()) screenOff = intent?.getBooleanExtra(EXTRA_SCREEN_OFF, false) == true
        ProjectionEventLog.record(
            "SERVICE",
            if (screenOff) "Projection request received (phone screen off, through Shizuku)." else "Projection request received."
        )
        // Explicit: the manifest declares both types, and mediaProjection without a consent throws on Android 14+.
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            createNotification(),
            if (screenOff) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
        if (stopping) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        streamingLocks.acquire()
        if (screenOff) {
            serviceScope.launch { startCapture(null) }
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData = intent?.parcelableIntent(EXTRA_RESULT_DATA)
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            fail("The sharing permission is invalid.")
            return START_NOT_STICKY
        }

        serviceScope.launch { startCapture(resultCode to resultData) }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        ProjectionEventLog.record("SERVICE", "Projection foreground service onDestroy called.")
        stopSession(stopProjection = true, reason = "Projection service stopped by Android.")
        streamingLocks.release()
        // Cancel only after any T-Box teardown stopSession() just launched has finished -
        // cancelling serviceScope immediately would abort transport.stop()/disconnect() mid-flight.
        val pendingCleanup = handleCleanupJob
        if (pendingCleanup != null) {
            pendingCleanup.invokeOnCompletion { serviceScope.cancel() }
        } else {
            serviceScope.cancel()
        }
        super.onDestroy()
    }

    /** [consent] is the screen-sharing consent; null with the phone's screen off, where Shizuku copies the screen. */
    private suspend fun startCapture(consent: Pair<Int, Intent>?) {
        if (stopping || !capturing.compareAndSet(false, true)) return
        hasReachedStreaming = false
        recoveryLoopGuard.reset()
        recoveryStreamGate.resetSession()
        ProjectionRuntime.publish(ProjectionRuntimeState.Starting)
        // Deliberately not named after a family: this runs before the session handle is in hand,
        // so the only honest word here is the neutral one. "EasyConn" was wrong on every KOVE.
        ProjectionEventLog.record("SERVICE", "Starting the dashboard handshake.")

        var handle = TBoxSessionRegistry.current()
            ?: return fail("No T-Box session is ready. Reconnect the motorcycle before sharing.")
        tBoxHandle = handle
        TBoxSessionRegistry.claim(SESSION_CONSUMER)
        observeActiveSession(handle)
        val geometryStore = TBoxDisplayGeometryStore(this)
        val savedArea = geometryStore.load(handle.motorcycle.ssid)?.let { geometry ->
            TBoxEvent.VideoArea(geometry.width, geometry.height)
        }
        val fallbackArea = TBoxModelProfile.fallbackVideoArea(
            handle.motorcycle.modelId,
            capabilityStore.load(handle.motorcycle)?.capabilities,
            ProfileOverride.byKey(handle.motorcycle.profileOverrideKey)
        )
        // The transport reports a failed handshake twice - as the return value here and as a
        // Stopped/FatalError event - and the event handler must not race this block. See
        // onTBoxFailureEvent.
        handshakeLinkLostReason.set(null)
        handshakeInFlight.set(true)
        val configurationResult = try {
            val firstAttemptStartedAt = SystemClock.elapsedRealtime()
            var result = handle.transport.negotiateVideoConfiguration(
                host = handle.host,
                savedArea = savedArea,
                fallbackArea = fallbackArea,
                videoAreaTimeoutMillis = VIDEO_AREA_TIMEOUT_MS
            )
            // A torn-down session fails at once; a dash that sat through the whole video-area
            // timeout was reachable and simply did not answer, and a second round would only
            // double the rider's wait before the same failure.
            val firstAttemptTimedOut =
                SystemClock.elapsedRealtime() - firstAttemptStartedAt >= VIDEO_AREA_TIMEOUT_MS
            val linkLostDuringFirstAttempt = handshakeLinkLostReason.get()
            if (result.isFailure && linkLostDuringFirstAttempt != null) {
                ProjectionEventLog.warning(
                    "T-BOX",
                    "Skipping video negotiation retry because the link dropped during handshake: " +
                        linkLostDuringFirstAttempt
                )
            } else if (result.isFailure && firstAttemptTimedOut) {
                ProjectionEventLog.warning(
                    "T-BOX",
                    "Video negotiation timed out after ${VIDEO_AREA_TIMEOUT_MS / 1000}s; " +
                        "not retrying: ${result.exceptionOrNull()?.message}"
                )
            } else if (result.isFailure) {
                // Whichever mode ran before this one called transport.stop() on end, which for the
                // real GPL transport fully tears down the underlying session, so a bare retry of
                // negotiateVideoConfiguration fails identically every time. Re-run discover() from
                // scratch instead, exactly like a rider's manual "Connect" retry does.
                ProjectionEventLog.warning(
                    "T-BOX",
                    "Video negotiation failed (first attempt): ${result.exceptionOrNull()?.message}. " +
                        "Re-discovering the T-Box before retrying."
                )
                val rediscovered = handle.transport.discover(handle.link, handle.motorcycle.modelId)
                val freshHost = rediscovered.getOrNull()
                if (freshHost == null) {
                    // Said out loud because the alternative reads identically in a log: a
                    // re-discovery that failed and a retry that was never reached both look like
                    // the warning above followed by nothing.
                    ProjectionEventLog.warning(
                        "T-BOX",
                        "Re-discovery failed, so there is no second negotiation attempt: " +
                            "${rediscovered.exceptionOrNull()?.message}"
                    )
                } else {
                    handle = handle.copy(host = freshHost)
                    tBoxHandle = handle
                    // install() starts the consumer list over, so the claim has to come after it.
                    TBoxSessionRegistry.install(handle)
                    TBoxSessionRegistry.claim(SESSION_CONSUMER)
                    result = handle.transport.negotiateVideoConfiguration(
                        host = handle.host,
                        savedArea = savedArea,
                        fallbackArea = fallbackArea,
                        videoAreaTimeoutMillis = VIDEO_AREA_TIMEOUT_MS
                    )
                }
            }
            result
        } finally {
            handshakeInFlight.set(false)
        }
        val linkLostDuringHandshake = handshakeLinkLostReason.getAndSet(null)
        configurationResult.exceptionOrNull()?.let {
            return fail(linkLostDuringHandshake ?: "T-Box video negotiation failed: ${it.message}")
        }
        if (linkLostDuringHandshake != null) {
            return fail(linkLostDuringHandshake)
        }
        val configuration = configurationResult.getOrThrow()
        val area = configuration.rawArea
        val quality = MotoHubSettings.videoQuality(this)
        // The transport's own profile wins when discovery changed it - a dash that answered Yunmo
        // after EasyConn found nothing is not the profile the saved motorcycle resolves to.
        val modelProfile = handle.transport.activeProtocolProfile ?: TBoxModelProfile.resolve(
            handle.motorcycle.modelId,
            capabilityStore.load(handle.motorcycle)?.capabilities,
            ProfileOverride.byKey(handle.motorcycle.profileOverrideKey)
        )
        // What this dash is actually being sent. Identical to the profile's own fields for every
        // recognised dash; for an unidentified one it is whichever rung TBoxWireLadder has reached.
        val sessionWire = TBoxWireLadder.configFor(applicationContext, handle.motorcycle, modelProfile)
        val profile = configuration.encoderProfile.copy(
            frameRate = modelProfile.encoderFrameRate ?: configuration.encoderProfile.frameRate,
            // The profile's rate, where it has one, is the base the rider's quality setting scales -
            // same as the negotiated one, so the setting keeps working on these dashes too.
            bitRate = quality.bitrateFor(
                modelProfile.encoderBitRate ?: configuration.encoderProfile.bitRate
            ),
            keyframeIntervalSeconds = sessionWire.encoderKeyframeIntervalSeconds,
            // Yunmo's split framing needs real keyframes to split; intra refresh would make them
            // rare. A profile can also demand plain IDRs for its decoder's sake (KOVE froze on
            // intra refresh); every other EasyConn dash keeps intra refresh.
            plainGopWithoutIntraRefresh =
                sessionWire.encoderPlainGopWithoutIntraRefresh ||
                    modelProfile.transportFamily == TBoxTransportFamily.YUNMO,
            // ThinkerRide's video header declares the exact stream size; encode precisely that
            // instead of the 16-aligned canvas, like the reference app does.
            width = if (modelProfile.encoderUsesExactVideoArea) {
                configuration.rawArea.width
            } else {
                configuration.encoderProfile.width
            },
            height = if (modelProfile.encoderUsesExactVideoArea) {
                configuration.rawArea.height
            } else {
                configuration.encoderProfile.height
            }
        )
        ProjectionEventLog.record("T-BOX", "Handshake completed.")
        if (configuration.source == TBoxVideoAreaSource.LIVE) {
            geometryStore.save(
                handle.motorcycle.ssid,
                DisplayGeometry(area.width, area.height)
            )
        } else {
            ProjectionEventLog.warning(
                "T-BOX",
                "The live TFT area was not received; using the saved geometry for " +
                    "${handle.motorcycle.ssid}."
            )
        }
        ProjectionEventLog.record(
            "T-BOX",
            "${configuration.source} TFT area ${area.width}x${area.height}; aligned AVC canvas " +
                "${profile.width}x${profile.height}."
        )
        ProjectionEventLog.record(
            "T-BOX",
            "Area video ${profile.width}x${profile.height} ${profile.frameRate}fps; " +
                "quality=${quality.name}, bitrate=${profile.bitRate}."
        )
        if (stopping) return

        try {
            val projection = consent?.let { (resultCode, resultData) ->
                getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, resultData)
                    ?: error("Android did not create the media projection")
            }
            // A null handler makes MediaProjection build one on the calling thread, and this
            // runs on a coroutine dispatcher with no Looper - which threw before the capture
            // ever started. The callback only reports that projection stopped, so the main
            // thread is the right place to receive it.
            projection?.registerCallback(projectionCallback, mainHandler)
            // Held from here, so a stop during the setup below ends it too.
            mediaProjection = projection
            backpressureGuard = VideoBackpressureGuard()
            deliveryProbe = VideoDeliveryProbe()
            DashboardDeliveryMonitor.clear()

            // The one dash that is fed stills instead of video. Everything below this block - the
            // encoder, its surface, the adaptive controller - is the path every other motorcycle
            // takes, unchanged; this branch returns before reaching any of it. `encoder` stays null,
            // which every later call site already tolerates (`encoder?.`, and the adaptive
            // controller's onTick returns immediately on a null encoder).
            if (modelProfile.usesJpegStills) {
                startJpegCapture(profile, modelProfile, handle)
                return
            }

            val activeEncoder = AvcEncoder(
                profile = profile,
                onAccessUnit = { accessUnit ->
                    if (stopping || recoveryRequested.get()) {
                        // Recovery intentionally stops and restarts the transport (and shutdown
                        // tears it down); drop frames quietly here without pushing into a
                        // half-recovered session or letting AvcEncoder treat expected outage
                        // gating as transport rejections or sync-frame spam.
                        true
                    } else if (handle.transport.offerAccessUnit(accessUnit)) {
                        backpressureGuard.onAccepted()
                        recoveryLoopGuard.onFrameAccepted()
                        deliveryProbe.onAccepted()?.let { publishDeliveryVerdict(it, handle, modelProfile) }
                        val accepted = framesAccepted.incrementAndGet()
                        frameLogThrottle.rateSuffixIfDue(accepted, SystemClock.elapsedRealtime())
                            ?.let { rate ->
                                ProjectionEventLog.record(
                                    "ENCODER",
                                    "Frames sent to T-Box: $accepted$rate."
                                )
                            }
                        true
                    } else {
                        // A single rejection is a pushFrame() overlap, not a dead link - only a
                        // sustained streak ends the session (see VideoBackpressureGuard).
                        val fatal = backpressureGuard.onRejected()
                        deliveryProbe.onRejected()?.let {
                            publishDeliveryVerdict(it, handle, modelProfile)
                        }
                        if (backpressureGuard.isStreakStart()) {
                            ProjectionEventLog.warning(
                                "ENCODER",
                                "The T-Box rejected an AVC frame; holding the session open while " +
                                    "the transport recovers. Rejected so far: " +
                                    "${backpressureGuard.totalRejections()}."
                            )
                        }
                        if (fatal && transportUnavailable.compareAndSet(false, true)) {
                            val streak = backpressureGuard.rejectionStreak()
                            val streakMillis = backpressureGuard.streakMillis()
                            serviceScope.launch {
                                if (!stopping) {
                                    handleRecoverableFailure(
                                        "The T-Box session no longer accepts video frames " +
                                            "($streak in a row over ${streakMillis}ms)."
                                    )
                                }
                            }
                        }
                        false
                    }
                },
                onFailure = { failure ->
                    // The drain thread must not release its own codec while it owns an output buffer.
                    serviceScope.launch {
                        if (!stopping) fail("AVC encoder stopped: ${failure.message}")
                    }
                }
            )
            activeEncoder.start()
            adaptiveVideoController.reset()
            if (videoStreamStartRequested.get()) {
                activeEncoder.requestSyncFrame("TFT consumer already requested video")
            }
            val surface = activeEncoder.inputSurface ?: error("AVC encoder has no input surface")
            val stoppedBeforeEncoder = synchronized(captureLifecycleLock) {
                if (stopping) {
                    true
                } else {
                    encoder = activeEncoder
                    false
                }
            }
            if (stoppedBeforeEncoder) {
                activeEncoder.stop()
                return
            }
            var activePacer: SurfaceFramePacer? = null
            val pacedSurface = if (MotoHubSettings.mirroringFramePacer(this)) {
                var createdPacer: SurfaceFramePacer? = null
                val pacer = SurfaceFramePacer(
                    outputSurface = surface,
                    width = profile.width,
                    height = profile.height,
                    maxFrameRate = profile.frameRate,
                    onFallbackToDirect = { reason ->
                        serviceScope.launch {
                            val failingPacer = createdPacer ?: return@launch
                            fallbackFromFramePacerToDirect(
                                reason = reason,
                                pacer = failingPacer,
                                activeEncoder = activeEncoder,
                                encoderSurface = surface,
                                profile = profile,
                                modelProfile = modelProfile
                            )
                        }
                    }
                )
                createdPacer = pacer
                val stoppedBeforePacer = synchronized(captureLifecycleLock) {
                    if (stopping) {
                        true
                    } else {
                        framePacer = pacer
                        false
                    }
                }
                if (stoppedBeforePacer) {
                    pacer.release()
                    return
                }
                val startedSurface = pacer.start()
                if (stopping) {
                    val ownedEncoder: AvcEncoder?
                    synchronized(captureLifecycleLock) {
                        if (framePacer === pacer) {
                            framePacer = null
                        }
                        ownedEncoder = if (encoder === activeEncoder) {
                            encoder = null
                            activeEncoder
                        } else {
                            null
                        }
                    }
                    pacer.release {
                        ownedEncoder?.stop()
                    }
                    return
                }
                if (startedSurface != null) {
                    activePacer = pacer
                    activeEncoder.setFrameCapListener { cap -> pacer.setFrameCap(cap) }
                    startedSurface
                } else {
                    synchronized(captureLifecycleLock) {
                        if (framePacer === pacer) {
                            framePacer = null
                        }
                    }
                    ProjectionEventLog.warning(
                        "ENCODER",
                        "Mirroring surface frame pacer unavailable; feeding capture display directly to encoder."
                    )
                    pacer.release()
                    null
                }
            } else {
                null
            }

            if (stopping) return
            openCaptureDisplay(pacedSurface ?: surface, profile, modelProfile)
            if (!stopping) {
                activePacer?.onCaptureAttached()
            }
            hasReachedStreaming = true
            ProjectionRuntime.publish(ProjectionRuntimeState.Streaming)
            ProjectionEventLog.record("SERVICE", "Android capture and streaming are active.")
            adaptiveJob?.cancel()
            adaptiveJob = serviceScope.launch {
                while (!stopping) {
                    delay(ADAPTIVE_TICK_MS)
                    adaptiveVideoController.onTick(
                        encoder = encoder,
                        linkDown = transportUnavailable.get() || recoveryRequested.get(),
                        awaitingStreamStart = !videoStreamStartRequested.get()
                    )
                }
            }
            scheduleAutoDim()
        } catch (failure: Throwable) {
            ProjectionEventLog.error("MIRROR", "Screen capture setup threw an exception.", failure)
            fail("Screen capture did not start: ${failure.message}")
        }
    }

    /**
     * The display the dash is fed from, drawing into [surface]: the screen-sharing virtual display, or with the
     * phone's screen off the copy of the phone's screen Shizuku makes.
     */
    private fun fallbackFromFramePacerToDirect(
        reason: String,
        pacer: SurfaceFramePacer,
        activeEncoder: AvcEncoder,
        encoderSurface: Surface,
        profile: EncoderProfile,
        modelProfile: TBoxModelProfile
    ) {
        val shouldFallback = synchronized(captureLifecycleLock) {
            !stopping && framePacer === pacer && encoder === activeEncoder
        }
        if (!shouldFallback) return
        if (!pacerFallbackActive.compareAndSet(false, true)) return
        ProjectionEventLog.warning(
            "ENCODER",
            "Mirroring surface frame pacer failed ($reason); switching to direct encoder surface."
        )
        activeEncoder.setFrameCapListener(null)
        if (!screenOff) {
            runCatching { virtualDisplay?.setSurface(null) }
        } else {
            shizukuRecoveryJob?.cancel()
            shizukuRecoveryJob = null
            runCatching { shizukuMirror?.close() }
            shizukuMirror = null
        }
        pacer.release {
            serviceScope.launch {
                try {
                    val stillActive = synchronized(captureLifecycleLock) {
                        if (framePacer === pacer) {
                            framePacer = null
                        }
                        !stopping && encoder === activeEncoder
                    }
                    if (!stillActive) return@launch
                    if (!screenOff) {
                        val display = virtualDisplay
                        if (display != null) {
                            display.setSurface(encoderSurface)
                        } else {
                            openCaptureDisplay(encoderSurface, profile, modelProfile)
                        }
                    } else {
                        openCaptureDisplay(encoderSurface, profile, modelProfile)
                    }
                    activeEncoder.requestSyncFrame("Mirroring fell back to direct encoder surface")
                    ProjectionEventLog.record(
                        "ENCODER",
                        "Mirroring switched to direct encoder surface after pacer fallback."
                    )
                } catch (failure: Throwable) {
                    if (!stopping) {
                        fail("Mirroring fallback to direct encoder surface failed: ${failure.message}")
                    }
                } finally {
                    pacerFallbackActive.set(false)
                }
            }
        }
    }
    private suspend fun openCaptureDisplay(surface: Surface, profile: EncoderProfile, modelProfile: TBoxModelProfile) {
        val dpi = modelProfile.virtualDisplayDpi ?: resources.displayMetrics.densityDpi
        if (!screenOff) {
            // Null only when a stop already ran: stopSession clears it.
            val projection = mediaProjection ?: error("Mirroring stopped during the setup")
            virtualDisplay = projection.createVirtualDisplay(
                "MOTO-HUB capture",
                profile.width,
                profile.height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            ) ?: error("Virtual display was not created")
        } else {
            val mirror = openShizukuMirror(surface, profile.width, profile.height, dpi)
                ?: error("Shizuku did not make the copy of the phone's screen")
            // A stop during the bind found nothing to close: the phone would stay awake and dark.
            if (stopping) {
                mirror.close()
                error("Mirroring stopped during the setup")
            }
            shizukuMirror = mirror
        }
    }

    private suspend fun openShizukuMirror(surface: Surface, width: Int, height: Int, dpi: Int): AutoCloseable? =
        ScreenOffMirror.open(this, surface, width, height, dpi) {
            serviceScope.launch { recoverShizukuMirror(surface, width, height, dpi) }
        }

    /**
     * Shizuku died under a screen-off session and took the copy of the screen with it. Shizuku is waited for
     * (a Shizuku with its watchdog on restarts within seconds) and the copy rebuilt on the same surface; after
     * [SHIZUKU_RECOVERY_MILLIS] the session ends and the rider is told.
     */
    private fun recoverShizukuMirror(surface: Surface, width: Int, height: Int, dpi: Int) {
        if (stopping || shizukuRecoveryJob?.isActive == true) return
        shizukuMirror?.close()
        shizukuMirror = null
        ProjectionEventLog.warning("SHIZUKU", "Shizuku stopped during mirroring with the phone screen off; waiting for it.")
        shizukuRecoveryJob = serviceScope.launch {
            val deadline = SystemClock.elapsedRealtime() + SHIZUKU_RECOVERY_MILLIS
            while (!stopping && SystemClock.elapsedRealtime() < deadline) {
                delay(SHIZUKU_RETRY_MILLIS)
                if (!ScreenOffMirror.ready()) continue
                val mirror = openShizukuMirror(surface, width, height, dpi) ?: continue
                if (stopping) {
                    mirror.close()
                    return@launch
                }
                shizukuMirror = mirror
                encoder?.requestSyncFrame("Copy of the phone's screen rebuilt after Shizuku restarted")
                ProjectionEventLog.record("SHIZUKU", "Copy of the phone's screen rebuilt after Shizuku restarted.")
                return@launch
            }
            if (!stopping) {
                notifyShizukuStopped()
                fail("Shizuku stopped: mirroring with the phone screen off ended.")
            }
        }
    }

    /** Tapped, it opens Shizuku, where the rider starts it again. */
    private fun notifyShizukuStopped() {
        val launch = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(MotoHubStrings.get("Shizuku stopped"))
            .setContentText(MotoHubStrings.get("Mirroring with the phone screen off ended. Tap to start Shizuku again."))
            .setAutoCancel(true)
            .apply {
                if (launch != null) {
                    setContentIntent(PendingIntent.getActivity(this@ProjectionSessionService, 3, launch, PendingIntent.FLAG_IMMUTABLE))
                }
            }
            .build()
        runCatching { getSystemService(NotificationManager::class.java).notify(SHIZUKU_NOTIFICATION_ID, notification) }
    }

    /** [shown] is what the rider reads; [message] is the log line, kept free of per-dash detail: the collector groups by it. */
    private fun fail(message: String, shown: String = message) {
        if (stopping) return
        ProjectionEventLog.error("MIRROR", message)
        ProjectionRuntime.publish(ProjectionRuntimeState.Failed(shown))
        stopSession(stopProjection = true, reason = message)
    }

    /**
     * The T-Box ending the EasyConn session or a fatal transport error previously went
     * straight to [fail], tearing down the whole mirroring session (and the user's granted
     * MediaProjection consent) on the very first transient hiccup - unlike
     * [io.motohub.android.androidauto.AndroidAutoSessionService], which retries within a
     * budget before giving up. This brings mirroring in line with that mode: the running
     * [MediaProjection]/[VirtualDisplay]/[AvcEncoder] are left alone -
     * only the T-Box transport needs to reconnect - so a recovered EasyConn session resumes
     * streaming without a new consent prompt.
     */
    /**
     * Routes a transport failure event, unless the handshake that produced it is still running and
     * about to report the same failure itself.
     */
    private fun onTBoxFailureEvent(message: String, linkLost: Boolean = false) {
        val ownedByHandshake =
            tBoxFailureOwnedByHandshake(handshakeInFlight.get(), "mirroring", message)
        if (ownedByHandshake != null) {
            if (linkLost) handshakeLinkLostReason.compareAndSet(null, message)
            // INFO, not DEBUG: this is the line that says why the session did NOT end here, and
            // the console hides DEBUG by default.
            ProjectionEventLog.record("WATCHDOG", ownedByHandshake)
            return
        }
        handleRecoverableFailure(message)
    }

    private fun handleRecoverableFailure(message: String) {
        if (stopping) return
        if (!hasReachedStreaming || !MotoHubSettings.autoRecovery(this)) {
            fail(message)
            return
        }
        requestTBoxRecovery(message)
    }

    private fun requestTBoxRecovery(reason: String) {
        if (!recoveryRequested.compareAndSet(false, true)) {
            ProjectionEventLog.debug("WATCHDOG", "Recovery already active; ignored: $reason")
            return
        }
        if (!recoveryLoopGuard.tryBeginRecovery()) {
            recoveryRequested.set(false)
            fail(
                "$reason Stopping after ${recoveryLoopGuard.maxConsecutiveRecoveries} " +
                    "consecutive recoveries without sustained video delivery."
            )
            return
        }
        ProjectionEventLog.warning("WATCHDOG", "Mirroring recovery requested: $reason")
        recoveryJob = serviceScope.launch {
            try {
                runMirroringRecoveryLoop(
                    giveUpMillis = RECOVERY_GIVE_UP_MILLIS,
                    streamStartTimeoutSeconds = RECOVERY_STREAM_START_TIMEOUT_MS / 1_000L,
                    adapter = object : MirroringRecoveryAdapter {
                        override fun isStopping(): Boolean = stopping
                        override fun nowMillis(): Long = SystemClock.elapsedRealtime()
                        override fun currentLink(): TBoxLink? = tBoxHandle?.link
                        override fun hasVisibleWindow(): Boolean = this@ProjectionSessionService.hasVisibleWindow()

                        override suspend fun reconnectTransport(attempt: Int, dropLink: Boolean): TBoxLink? =
                            recoverTBoxStream(reason, attempt, dropLink)

                        override suspend fun awaitStreamActive(): RecoveryStreamOutcome {
                            val transport = tBoxHandle?.transport
                            return recoveryStreamGate.awaitStreamActive(
                                timeoutMillis = RECOVERY_STREAM_START_TIMEOUT_MS,
                                hasStreamingEvidence = { transport?.hasDashPulledVideo() == true }
                            )
                        }

                        override fun onPullsObservedWithoutStreamStart() {
                            acceptPullsAsStreamStart()
                        }

                        override fun onRecovered(attempt: Int) {
                            resumeFrameDelivery()
                            encoder?.requestSyncFrame("mirroring T-Box stream recovered")
                            ProjectionEventLog.record(
                                "WATCHDOG",
                                "Mirroring T-Box stream recovered on attempt $attempt."
                            )
                        }

                        override fun onAttemptFailed(attempt: Int, message: String) {
                            ProjectionEventLog.warning(
                                "WATCHDOG",
                                "Mirroring recovery attempt $attempt failed: $message"
                            )
                            ProjectionSourceHealth.noteTrouble(
                                "Mirroring recovery attempt $attempt failed"
                            )
                        }

                        override fun onSilentAttempt(attempt: Int, message: String) {
                            ProjectionEventLog.warning(
                                "WATCHDOG",
                                "Mirroring recovery attempt $attempt connected without video: $message"
                            )
                        }

                        override fun onKeptSilentSessionAfterRetry(attempt: Int) {
                            // Frames flow again so a slow dash can still pick the stream up.
                            resumeFrameDelivery()
                            ProjectionEventLog.warning(
                                "WATCHDOG",
                                "Mirroring not recovered: attempt $attempt stayed silent for " +
                                    "${RECOVERY_STREAM_START_TIMEOUT_MS / 1_000L}s after retry; " +
                                    "keeping the connected session open rather than looping."
                            )
                            ProjectionSourceHealth.noteTrouble(
                                "Mirroring recovery left the dashboard without video"
                            )
                            warnDashWithoutVideo()
                        }

                        override fun onCancelPending() {
                            recoveryStreamGate.cancelPending()
                        }

                        override fun onTimedOut(attempts: Int, lastFailure: String?) {
                            recoveryRequested.set(false)
                            ProjectionSourceHealth.noteTrouble(
                                "Mirroring recovery timed out after $attempts attempt(s)"
                            )
                            val message = "Mirroring recovery timed out after " +
                                "${RECOVERY_GIVE_UP_MILLIS / 1_000L} seconds ($attempts attempt(s))."
                            fail(
                                message,
                                shown = message + lastFailure?.let { " Last attempt: $it" }.orEmpty()
                            )
                        }

                        override suspend fun delayRetry() {
                            delay(RECOVERY_RETRY_MILLIS)
                        }
                    }
                )
            } catch (cancelled: CancellationException) {
                // Only here: every other exit has already cleared the flag, and by now it may
                // belong to a newer recovery.
                recoveryRequested.set(false)
                throw cancelled
            }
        }
    }

    /** Lets frames through again once a recovery is over, whether or not the dash took the stream. */
    private fun resumeFrameDelivery() {
        // Absorb frames dropped while the transport was down before opening the
        // adaptive gate back up; a fast (<5s) recovery completes between two ticks.
        adaptiveVideoController.onLinkRecovered(encoder)
        backpressureGuard.onAccepted()
        transportUnavailable.set(false)
        recoveryRequested.set(false)
    }

    private fun acceptPullsAsStreamStart() {
        videoStreamStartRequested.set(true)
        adaptiveVideoController.onStreamStarted(encoder)
        ProjectionEventLog.record(
            "WATCHDOG",
            "Dashboard began pulling video without re-sending STREAM_START; " +
                "treating recovery as active."
        )
    }

    /** Tells the rider the dash has no picture, and withdraws the notice if video starts late. */
    private fun warnDashWithoutVideo() {
        val manager = getSystemService(NotificationManager::class.java)
        val openApp = PendingIntent.getActivity(
            this,
            3,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = MotoHubStrings.get(
            "The connection came back without the picture. Open MOTO-HUB, then stop and start mirroring again."
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(MotoHubStrings.get("The dash is not showing video"))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(SILENT_DASH_NOTIFICATION_ID, notification) }
        if (stopping) {
            // The session ended while this was being posted, after its own cleanup had run.
            manager.cancel(SILENT_DASH_NOTIFICATION_ID)
            return
        }
        silentDashWatchJob?.cancel()
        silentDashWatchJob = serviceScope.launch {
            while (!stopping && !videoStreamStartRequested.get()) {
                if (tBoxHandle?.transport?.hasDashPulledVideo() == true) {
                    acceptPullsAsStreamStart()
                } else {
                    delay(SILENT_DASH_POLL_MS)
                }
            }
            if (stopping) return@launch
            manager.cancel(SILENT_DASH_NOTIFICATION_ID)
            encoder?.requestSyncFrame("dashboard took video after a silent recovery")
            ProjectionEventLog.record("WATCHDOG", "The dashboard is taking video again.")
        }
    }

    private fun hasVisibleWindow(): Boolean {
        val state = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(state)
        return !TBoxWifiDirectConnector.hasNoVisibleWindow(state.importance)
    }

    private suspend fun recoverTBoxStream(reason: String, attempt: Int, dropLink: Boolean): TBoxLink {
        val previousHandle = tBoxHandle ?: error("No T-Box session is available for recovery")
        ProjectionEventLog.record(
            "WATCHDOG",
            "Reconnecting mirroring EasyConn, attempt=$attempt, reason=$reason."
        )
        transportEventsJob?.cancel()
        networkEventsJob?.cancel()
        transportEventsJob = null
        networkEventsJob = null
        p2pGroupWatcher?.close()
        p2pGroupWatcher = null
        previousHandle.transport.stop()
        videoStreamStartRequested.set(false)
        backpressureGuard.onAccepted()
        // Asked again at the last moment: the transport stop above takes time, and once the group
        // is gone Android refuses to form a new one for an app that has left the screen.
        val rebuildLink = dropLink && hasVisibleWindow()
        if (dropLink) {
            ProjectionEventLog.record(
                "WATCHDOG",
                if (rebuildLink) {
                    "Rebuilding the Wi-Fi Direct link."
                } else {
                    "Keeping the Wi-Fi Direct link: the app left the screen before the rebuild."
                }
            )
        }
        // Keep the link on the first pass for fast reconnects; drop a locally owned Wi-Fi Direct
        // group only after a silent reconnect proved the reused link was wedged and a visible
        // window allows forming a fresh one.
        TBoxSessionRegistry.clear(previousHandle, retainLinkForRecovery = !rebuildLink)
        recoveryKeptLink = !rebuildLink
        if (rebuildLink) {
            delay(ESCALATED_LINK_SETTLE_MS)
        } else if (dropLink) {
            // The loop skips its usual settle when it expects a rebuild.
            delay(RECOVERY_RETRY_MILLIS)
        }

        val link = TBoxLinkResolver.reacquire(
            applicationContext,
            previousHandle.networkConnector,
            previousHandle.motorcycle,
            NETWORK_REJOIN_WAIT_MILLIS,
            if (rebuildLink) null else previousHandle.link,
            attempt
        )
        TBoxSessionRegistry.retainRecoveryLink(link)
        recoveryKeptLink = true
        previousHandle.transport.configureProtocolProfile(
            TBoxModelProfile.resolve(
                previousHandle.motorcycle.modelId,
                capabilityStore.load(previousHandle.motorcycle)?.capabilities,
                ProfileOverride.byKey(previousHandle.motorcycle.profileOverrideKey)
            ),
            previousHandle.motorcycle
        )
        val host = previousHandle.transport.discover(link, previousHandle.motorcycle.modelId).getOrThrow()
        val recoveredHandle = previousHandle.copy(host = host, link = link)
        tBoxHandle = recoveredHandle
        // install() starts the consumer list over, so the claim has to come after it.
        TBoxSessionRegistry.install(recoveredHandle)
        recoveryKeptLink = false
        TBoxSessionRegistry.claim(SESSION_CONSUMER)
        recoveryStreamGate.beginRecoveryAttempt()
        observeActiveSession(recoveredHandle)
        recoveredHandle.transport.start(host).getOrThrow()
        return link
    }

    private fun observeActiveSession(handle: TBoxSessionHandle) {
        transportEventsJob?.cancel()
        networkEventsJob?.cancel()
        transportEventsJob = serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
            handle.transport.events.collect { event ->
                if (stopping) return@collect
                when (event) {
                    is TBoxEvent.Capabilities -> {
                        capabilityStore.recordCapabilities(handle.motorcycle, event.value)
                        ProjectionEventLog.record(
                            "T-BOX",
                            "Capability snapshot saved for ${handle.motorcycle.ssid}."
                        )
                    }
                    TBoxEvent.VideoStreamStart -> {
                        recoveryStreamGate.onStreamStarted()
                        adaptiveVideoController.onStreamStarted(encoder)
                        videoStreamStartRequested.set(true)
                        encoder?.requestSyncFrame("TFT consumer requested mirroring video")
                    }
                    is TBoxEvent.Warning -> ProjectionEventLog.record("T-BOX", event.message)
                    is TBoxEvent.FatalError -> {
                        val message = "T-Box error: ${event.message}"
                        recoveryStreamGate.onTransportFailed(message)
                        onTBoxFailureEvent(message)
                    }
                    TBoxEvent.Stopped -> {
                        val message = "The T-Box ended the session."
                        recoveryStreamGate.onTransportFailed(message)
                        onTBoxFailureEvent(message)
                    }
                    is TBoxEvent.VideoArea -> Unit
                    is TBoxEvent.Touch -> Unit
                }
            }
        }
        networkEventsJob = serviceScope.launch {
            handle.networkConnector.events.collect { event ->
                if (event is TBoxNetworkEvent.Lost && !stopping) {
                    val message = "T-Box Wi-Fi connection lost."
                    recoveryStreamGate.onTransportFailed(message)
                    onTBoxFailureEvent(message, linkLost = true)
                }
            }
        }
        // A Wi-Fi Direct group has no ConnectivityManager network, so the Lost event above never
        // fires for it; watch the P2P broadcasts and recover through the same retry budget as a
        // transport error instead of waiting for the frame watchdog.
        p2pGroupWatcher?.close()
        p2pGroupWatcher = (handle.link as? io.motohub.android.tbox.TBoxLink.WifiDirect)?.watchGroupLost {
            if (!stopping) {
                val message = "The Wi-Fi Direct group with the dash was lost."
                recoveryStreamGate.onTransportFailed(message)
                serviceScope.launch {
                    onTBoxFailureEvent(message, linkLost = true)
                }
            }
        }
    }

    @Synchronized
    private fun stopSession(stopProjection: Boolean, reason: String) {
        if (stopping) return
        stopping = true
        ProjectionEventLog.record(
            "SERVICE",
            "Stopping mirroring session: stopProjection=$stopProjection, reason=$reason, frames=${framesAccepted.get()}."
        )
        transportEventsJob?.cancel()
        transportEventsJob = null
        networkEventsJob?.cancel()
        networkEventsJob = null
        p2pGroupWatcher?.close()
        p2pGroupWatcher = null
        adaptiveJob?.cancel()
        adaptiveJob = null
        recoveryJob?.cancel()
        recoveryJob = null
        silentDashWatchJob?.cancel()
        silentDashWatchJob = null
        getSystemService(NotificationManager::class.java).cancel(SILENT_DASH_NOTIFICATION_ID)
        recoveryRequested.set(false)
        hasReachedStreaming = false
        handshakeLinkLostReason.set(null)
        videoStreamStartRequested.set(false)
        recoveryStreamGate.resetSession()
        recoveryLoopGuard.reset()
        mainHandler.removeCallbacks(autoDimRunnable)
        if (::displayDimmer.isInitialized) {
            displayDimmer.close()
        }
        streamingLocks.release()
        virtualDisplay?.release()
        virtualDisplay = null
        shizukuRecoveryJob?.cancel()
        shizukuRecoveryJob = null
        shizukuMirror?.close()
        shizukuMirror = null
        pacerFallbackActive.set(false)
        val pacerToRelease: SurfaceFramePacer?
        val encoderToStop: AvcEncoder?
        synchronized(captureLifecycleLock) {
            pacerToRelease = framePacer
            framePacer = null
            encoderToStop = encoder
            encoder = null
        }
        if (pacerToRelease != null) {
            pacerToRelease.release {
                encoderToStop?.stop()
            }
        } else {
            encoderToStop?.stop()
        }
        jpegSource?.stop()
        jpegSource = null
        adaptiveVideoController.reset()
        mediaProjection?.unregisterCallback(projectionCallback)
        if (stopProjection) mediaProjection?.stop()
        mediaProjection = null

        // Only release the handle this mode owns: the old `?: current()` fallback let a mode
        // that never started tear down whatever session happened to be active.
        // A recovery that ends here still owns the link it kept or built: releaseAndClear below is handed
        // the session it replaced and leaves it alone, so the hotspot and Bluetooth link would stay up.
        if (recoveryKeptLink) {
            recoveryKeptLink = false
            TBoxSessionRegistry.releaseRetainedLink()
        }
        val releasedHandle = tBoxHandle
        tBoxHandle = null
        if (releasedHandle != null) {
            handleCleanupJob = serviceScope.launch {
                // Another mode may still be streaming on this session.
                if (TBoxSessionRegistry.releaseAndClear(SESSION_CONSUMER, releasedHandle)) {
                    releasedHandle.transport.stop()
                    // The network itself is the registry's to drop: clear() released the
                    // session's lease on the shared connector, which disconnects only when
                    // no other owner (the Hub UI, the AIDL bridge) still needs it.
                }
            }
        } else {
            TBoxSessionRegistry.release(SESSION_CONSUMER)
        }
        if (ProjectionRuntime.state.value !is ProjectionRuntimeState.Failed) {
            ProjectionEventLog.record("STOP", reason)
            ProjectionRuntime.publish(ProjectionRuntimeState.Stopped(reason))
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun log(message: String) {
        ProjectionEventLog.record("ENCODER", message)
    }

    private fun createNotification(): android.app.Notification {
        val openApp = PendingIntent.getActivity(
            this,
            3,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(R.string.projection_notification_title))
        .setContentText(
            if (::displayDimmer.isInitialized && displayDimmer.isDimmed) {
                getString(R.string.projection_notification_dimmed_text)
            } else {
                getString(R.string.projection_notification_text)
            }
        )
        .setContentIntent(openApp)
        .setOnlyAlertOnce(true)
        .setOngoing(true)

        if (::displayDimmer.isInitialized && displayDimmer.isDimmed) {
            builder.addAction(
                R.drawable.ic_notification,
                getString(R.string.restore_phone_display),
                serviceAction(ACTION_RESTORE_DISPLAY, 1)
            )
        } else if (!screenOff && PhoneDisplayDimmer.canDim(this)) {
            builder.addAction(
                R.drawable.ic_notification,
                getString(R.string.dim_phone_display),
                serviceAction(ACTION_DIM_DISPLAY, 2)
            )
        }

        builder
        .addAction(
            R.drawable.ic_notification,
            getString(R.string.stop_projection),
            serviceAction(ACTION_STOP, 0)
        )
        return builder.build()
    }

    private fun serviceAction(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, ProjectionSessionService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun scheduleAutoDim() {
        mainHandler.removeCallbacks(autoDimRunnable)
        if (!screenOff && PhoneDisplayDimPreferences.isEnabled(this) && PhoneDisplayDimmer.canDim(this)) {
            mainHandler.postDelayed(autoDimRunnable, AUTO_DIM_DELAY_MS)
        }
    }

    private fun setDisplayDimmed(dimmed: Boolean) {
        mainHandler.removeCallbacks(autoDimRunnable)
        if (dimmed) {
            if (stopping) return
            if (!displayDimmer.dim()) {
                if (stopping) return
                Log.w(TAG, "Unable to activate phone display dimmer")
                ProjectionEventLog.warning("DISPLAY", "Unable to activate the phone display dimmer.")
                return
            }
            ProjectionEventLog.record("DISPLAY", "Phone display dimmer enabled.")
        } else {
            displayDimmer.restore()
            ProjectionEventLog.record("DISPLAY", "Phone display dimmer disabled.")
        }
        if (stopping) return
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            createNotification()
        )
    }

    override fun onCreate() {
        super.onCreate()
        ProjectionEventLog.record("SERVICE", "Projection foreground service created.")
        displayDimmer = PhoneDisplayDimmer(this)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.projection_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = getString(R.string.projection_channel_description) }
        )
    }

    private fun Intent.parcelableIntent(key: String): Intent? =
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(key, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") getParcelableExtra(key) as? Intent
        }

    companion object {
        private const val SESSION_CONSUMER = "mirroring"
        // New id prevents Android from retaining the silent channel created by older builds.
        private const val CHANNEL_ID = "projection_session_v2"
        private const val TAG = "ProjectionSession"
        private const val NOTIFICATION_ID = 4101
        private const val ACTION_STOP = "io.motohub.android.action.STOP_PROJECTION"
        private const val ACTION_DIM_DISPLAY = "io.motohub.android.action.DIM_DISPLAY"
        private const val ACTION_RESTORE_DISPLAY = "io.motohub.android.action.RESTORE_DISPLAY"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val EXTRA_SCREEN_OFF = "screen_off"
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val SHIZUKU_NOTIFICATION_ID = 4102
        private const val SILENT_DASH_NOTIFICATION_ID = 4103
        private const val SILENT_DASH_POLL_MS = 1_000L
        private const val SHIZUKU_RECOVERY_MILLIS = 20_000L
        private const val SHIZUKU_RETRY_MILLIS = 1_000L
        private const val VIDEO_AREA_TIMEOUT_MS = 10_000L
        private const val AUTO_DIM_DELAY_MS = 5_000L
        private const val ADAPTIVE_TICK_MS = 5_000L
        private const val NETWORK_REJOIN_WAIT_MILLIS = 75_000L
        private const val RECOVERY_RETRY_MILLIS = 5_000L
        private const val RECOVERY_GIVE_UP_MILLIS = 120_000L
        private const val RECOVERY_STREAM_START_TIMEOUT_MS =
            AdaptiveVideoPolicy.STARTUP_LOSS_GATE_TIMEOUT_MS
        private const val ESCALATED_LINK_SETTLE_MS = 1_500L

        /**
         * Returns false when Android refuses the start instead of letting the refusal crash the
         * app. The consent result can be delivered while the activity is started but not yet
         * resumed, and some ROMs refuse a foreground start in that window
         * (ForegroundServiceStartNotAllowedException - Xiaomi, rider D0E3-143E-20CC, two out of
         * two). The caller holds the consent and retries once the activity is back in front.
         */
        fun start(context: Context, resultCode: Int, resultData: Intent): Boolean = start(
            context,
            Intent(context, ProjectionSessionService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
        )

        /** Mirroring with the phone's screen off: Shizuku copies the phone's screen, no screen-sharing consent. */
        fun startScreenOff(context: Context): Boolean = start(
            context,
            Intent(context, ProjectionSessionService::class.java).putExtra(EXTRA_SCREEN_OFF, true)
        )

        private fun start(context: Context, intent: Intent): Boolean {
            return runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { failure ->
                    ProjectionEventLog.error(
                        "SERVICE",
                        "Android refused to start the mirroring service " +
                            "(${failure.javaClass.simpleName}: ${failure.message}).",
                        failure
                    )
                }
                .isSuccess
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, ProjectionSessionService::class.java).setAction(ACTION_STOP)
            )
        }

        fun dimDisplay(context: Context) {
            context.startService(
                Intent(context, ProjectionSessionService::class.java).setAction(ACTION_DIM_DISPLAY)
            )
        }

        fun restoreDisplay(context: Context) {
            context.startService(
                Intent(context, ProjectionSessionService::class.java).setAction(ACTION_RESTORE_DISPLAY)
            )
        }
    }

    /**
     * Captures the display as JPEG stills for a profile that asks for them, and hands each one to
     * the Yunmo transport.
     *
     * Split out rather than inlined so the encoder path above reads exactly as it did before. The
     * two share only the media projection and the virtual-display call; there is no encoder here,
     * no bitrate to adapt and no access units, so none of the surrounding machinery applies.
     */
    private suspend fun startJpegCapture(
        profile: EncoderProfile,
        modelProfile: TBoxModelProfile,
        handle: TBoxSessionHandle
    ) {
        val transport = handle.transport
        val source = JpegDisplaySource(
            width = profile.width,
            height = profile.height,
            frameRate = profile.frameRate,
            onFrame = { jpeg, frameId ->
                if (stopping || recoveryRequested.get()) {
                    // Do not offer stills or advance RecoveryLoopGuard / JpegDisplaySource's
                    // frameId while the transport is stopping or recovering.
                    false
                } else {
                    val accepted = (transport as? SelectingTBoxTransport)
                        ?.offerJpegFrame(jpeg, frameId) ?: false
                    if (accepted) {
                        recoveryLoopGuard.onFrameAccepted()
                        val sent = framesAccepted.incrementAndGet()
                        frameLogThrottle.rateSuffixIfDue(sent, SystemClock.elapsedRealtime())
                            ?.let { rate ->
                                ProjectionEventLog.record(
                                    "JPEG",
                                    "Stills sent to the dashboard: $sent$rate."
                                )
                            }
                    }
                    accepted
                }
            },
            onFailure = { failure ->
                serviceScope.launch { if (!stopping) fail("JPEG capture stopped: ${failure.message}") }
            }
        )
        source.start()
        val surface = source.surface ?: error("JPEG capture has no surface")
        jpegSource = source
        openCaptureDisplay(surface, profile, modelProfile)
        hasReachedStreaming = true
        ProjectionRuntime.publish(ProjectionRuntimeState.Streaming)
        ProjectionEventLog.record(
            "SERVICE",
            "Android capture and streaming are active (JPEG stills, ${profile.width}x${profile.height})."
        )
        scheduleAutoDim()
    }
}
