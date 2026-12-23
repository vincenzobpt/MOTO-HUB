// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.session

import io.motohub.android.tbox.TBoxLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Outcome of verifying that a recovered T-Box session actually began consuming video. */
sealed interface RecoveryStreamOutcome {
    /** The dashboard sent `STREAM_START` for the recovered session. */
    data object Started : RecoveryStreamOutcome

    /**
     * The dashboard actively pulled video frames even without re-sending `STREAM_START`
     * after reconnect, proving the recovered video path is working.
     */
    data object PullsObserved : RecoveryStreamOutcome

    /**
     * This session never received `STREAM_START` during initial startup, so requiring one
     * after recovery could falsely reject a firmware that streams without signalling it.
     */
    data object Skipped : RecoveryStreamOutcome

    /**
     * The control handshake completed, but the dashboard stayed silent past the timeout
     * with neither `STREAM_START` nor video pulls (the "silent black-screen recovery" pattern).
     */
    data object TimedOut : RecoveryStreamOutcome

    /** The recovered transport or underlying link failed while waiting for video. */
    data class TransportFailed(val reason: String) : RecoveryStreamOutcome
}

/**
 * Verifies that a recovered mirroring transport actually resumes video consumption instead of
 * declaring victory on a silent control-only reconnect.
 *
 * Field logs (SRT 900 SX over Wi-Fi Direct) showed EasyConn reconnecting cleanly on a reused
 * P2P group while the dashboard never sent `CAPTURE_CONFIG`/`STREAM_START` and never opened
 * the video socket (`dashPulls=0`), leaving the TFT black while MOTO-HUB reported Streaming.
 *
 * Accepts either `STREAM_START` or live dashboard video pulls as proof of streaming so a firmware
 * that skips re-sending `STREAM_START` after reconnect still succeeds cleanly.
 */
class RecoveryStreamGate {
    private val lock = Any()
    private var everReceivedStreamStart = false
    private var startedInCurrentAttempt = false
    private var pendingWait: CompletableDeferred<RecoveryStreamOutcome>? = null

    /** Resets all state for a brand-new mirroring session. */
    fun resetSession() {
        val toCancel = synchronized(lock) {
            everReceivedStreamStart = false
            startedInCurrentAttempt = false
            pendingWait.also { pendingWait = null }
        }
        toCancel?.cancel()
    }

    /**
     * Arms the gate right before subscribing to and starting a recovered transport so a
     * `VideoStreamStart` (or failure) emitted synchronously during `transport.start()` is never
     * missed.
     */
    fun beginRecoveryAttempt() {
        val previous = synchronized(lock) {
            startedInCurrentAttempt = false
            pendingWait.also { pendingWait = CompletableDeferred() }
        }
        previous?.cancel()
    }

    /** Records that the dashboard signalled `TBoxEvent.VideoStreamStart`. */
    fun onStreamStarted() {
        val deferred = synchronized(lock) {
            everReceivedStreamStart = true
            startedInCurrentAttempt = true
            pendingWait
        }
        deferred?.complete(RecoveryStreamOutcome.Started)
    }

    /**
     * Aborts any active post-recovery wait immediately when the recovered transport or its
     * underlying Wi-Fi / Wi-Fi Direct link fails.
     */
    fun onTransportFailed(reason: String) {
        val deferred = synchronized(lock) { pendingWait }
        deferred?.complete(RecoveryStreamOutcome.TransportFailed(reason))
    }

    /** Cancels an in-flight wait without forgetting whether this dash normally sends `STREAM_START`. */
    fun cancelPending() {
        val toCancel = synchronized(lock) {
            pendingWait.also { pendingWait = null }
        }
        toCancel?.cancel()
    }

    /**
     * Waits up to [timeoutMillis] for evidence that the recovered session is consuming video:
     * either `STREAM_START` (via [onStreamStarted]) or active dashboard video pulls reported by
     * [hasStreamingEvidence] (checked every [pollIntervalMillis]).
     */
    suspend fun awaitStreamActive(
        timeoutMillis: Long,
        pollIntervalMillis: Long = DEFAULT_EVIDENCE_POLL_MILLIS,
        hasStreamingEvidence: () -> Boolean = { false }
    ): RecoveryStreamOutcome {
        val deferred = synchronized(lock) {
            if (!everReceivedStreamStart) {
                pendingWait = null
                return RecoveryStreamOutcome.Skipped
            }
            if (startedInCurrentAttempt) {
                pendingWait = null
                return RecoveryStreamOutcome.Started
            }
            pendingWait ?: CompletableDeferred<RecoveryStreamOutcome>().also { pendingWait = it }
        }
        if (hasStreamingEvidence()) {
            synchronized(lock) {
                if (pendingWait === deferred) pendingWait = null
            }
            return RecoveryStreamOutcome.PullsObserved
        }
        return try {
            withTimeoutOrNull(timeoutMillis) {
                coroutineScope {
                    val evidencePoller = launch {
                        while (!deferred.isCompleted) {
                            delay(pollIntervalMillis)
                            if (hasStreamingEvidence()) {
                                deferred.complete(RecoveryStreamOutcome.PullsObserved)
                                break
                            }
                        }
                    }
                    try {
                        deferred.await()
                    } finally {
                        evidencePoller.cancel()
                    }
                }
            } ?: RecoveryStreamOutcome.TimedOut
        } finally {
            synchronized(lock) {
                if (pendingWait === deferred) pendingWait = null
            }
        }
    }

    companion object {
        const val DEFAULT_EVIDENCE_POLL_MILLIS = 250L
    }
}

/**
 * Decides whether an escalated recovery attempt (after a silent reconnect with no `STREAM_START`
 * or video pulls) should tear down the existing link before reacquiring.
 *
 * Only a locally owned Wi-Fi Direct group that can actually be released and re-formed is dropped,
 * and at most once per recovery:
 * - Never drop while MOTO-HUB has no visible window (`hasVisibleWindow == false`): Android 16 can
 *   refuse `discoverPeers()`/`connect()` from the background for minutes, turning a black screen
 *   into a lost session. Retry PXC on the existing link instead.
 * - Never drop more than once per recovery (`alreadyEscalatedInRecovery == true`).
 * - Never drop a group formed by the companion app (`formedElsewhere`), a group configured to stay
 *   up (`!releaseGroupOnDisconnect`, i.e. `keepWifiDirectAfterDisconnect`), or a hotspot/AP link.
 */
internal fun shouldDropLinkOnEscalatedRecovery(
    link: TBoxLink?,
    escalateLink: Boolean,
    hasVisibleWindow: Boolean,
    alreadyEscalatedInRecovery: Boolean
): Boolean = escalateLink &&
    !alreadyEscalatedInRecovery &&
    hasVisibleWindow &&
    link is TBoxLink.WifiDirect &&
    !link.formedElsewhere &&
    link.releaseGroupOnDisconnect

/** Raised when a recovered control connection stays silent without video past the gate window. */
internal class SilentRecoveryException(
    val escalateLinkNext: Boolean,
    message: String
) : IllegalStateException(message)

/**
 * Seam for unit-testing the mirroring recovery loop's escalation, link-retention, and retry-delay
 * wiring without Android Service / MediaProjection dependencies.
 */
internal interface MirroringRecoveryAdapter {
    fun isStopping(): Boolean
    fun nowMillis(): Long
    fun currentLink(): TBoxLink?
    fun hasVisibleWindow(): Boolean
    suspend fun reconnectTransport(attempt: Int, dropLink: Boolean): TBoxLink?
    suspend fun awaitStreamActive(): RecoveryStreamOutcome
    fun onPullsObservedWithoutStreamStart()
    fun onRecovered(attempt: Int)
    fun onAttemptFailed(attempt: Int, message: String)
    fun onSilentAttempt(attempt: Int, message: String)
    /** The session stays open but the dashboard shows no video: the rider has to be told. */
    fun onKeptSilentSessionAfterRetry(attempt: Int)
    fun onCancelPending()
    fun onTimedOut(attempts: Int, lastFailure: String?)
    suspend fun delayRetry()
}

/**
 * Runs the bounded mirroring recovery loop used by [ProjectionSessionService].
 *
 * After a silent reconnect (PXC connected, neither `STREAM_START` nor pulls within the gate
 * window), retries at most [maxSilentRetries] time:
 * - If a locally owned Wi-Fi Direct group can be dropped (visible window, not
 *   `keepWifiDirectAfterDisconnect`, not yet escalated), escalates immediately to a fresh group
 *   (at most once per recovery).
 * - Otherwise (no visible window, hotspot/AP, `keepWifiDirectAfterDisconnect`, or
 *   `formedElsewhere`), waits [MirroringRecoveryAdapter.delayRetry] and retries PXC on the
 *   existing link without dropping it.
 * - If the transport connects cleanly again and stays silent past the gate after that retry,
 *   keeps the live session open rather than looping until the 120s give-up kills MediaProjection
 *   consent (preserving slow dashes that take >20s to send `STREAM_START`). That is not a
 *   recovery: it ends in [MirroringRecoveryAdapter.onKeptSilentSessionAfterRetry], never in
 *   [MirroringRecoveryAdapter.onRecovered].
 *
 * @return false when the dashboard was left without video, the recovery gave up, or it was stopped.
 */
internal suspend fun runMirroringRecoveryLoop(
    giveUpMillis: Long,
    streamStartTimeoutSeconds: Long,
    adapter: MirroringRecoveryAdapter,
    maxSilentRetries: Int = 1
): Boolean {
    val deadline = adapter.nowMillis() + giveUpMillis
    var attempt = 0
    var lastFailure: String? = null
    var escalateLink = false
    var alreadyEscalatedInRecovery = false
    var silentRetriesUsed = 0
    while (!adapter.isStopping() && adapter.nowMillis() < deadline) {
        attempt++
        val shouldEscalate = escalateLink
        escalateLink = false
        try {
            val dropLink = shouldDropLinkOnEscalatedRecovery(
                link = adapter.currentLink(),
                escalateLink = shouldEscalate,
                hasVisibleWindow = adapter.hasVisibleWindow(),
                alreadyEscalatedInRecovery = alreadyEscalatedInRecovery
            )
            if (dropLink) alreadyEscalatedInRecovery = true
            val recoveredLink = adapter.reconnectTransport(attempt, dropLink)
            when (val outcome = adapter.awaitStreamActive()) {
                RecoveryStreamOutcome.Started,
                RecoveryStreamOutcome.Skipped -> Unit
                RecoveryStreamOutcome.PullsObserved -> adapter.onPullsObservedWithoutStreamStart()
                is RecoveryStreamOutcome.TransportFailed ->
                    throw IllegalStateException(
                        "Recovered transport failed before video streaming resumed: ${outcome.reason}"
                    )
                RecoveryStreamOutcome.TimedOut -> {
                    if (silentRetriesUsed >= maxSilentRetries) {
                        adapter.onKeptSilentSessionAfterRetry(attempt)
                        return false
                    } else {
                        val visibleWindow = adapter.hasVisibleWindow()
                        val willDropNext = shouldDropLinkOnEscalatedRecovery(
                            link = recoveredLink,
                            escalateLink = true,
                            hasVisibleWindow = visibleWindow,
                            alreadyEscalatedInRecovery = alreadyEscalatedInRecovery
                        )
                        val nextStep = when {
                            willDropNext -> "escalating to a fresh Wi-Fi Direct link."
                            recoveredLink is TBoxLink.WifiDirect && !visibleWindow ->
                                "retrying on the existing link (app has no visible window)."
                            else -> "retrying recovery on the existing link."
                        }
                        throw SilentRecoveryException(
                            escalateLinkNext = willDropNext,
                            message = "Dashboard neither sent STREAM_START nor pulled video within " +
                                "${streamStartTimeoutSeconds}s; $nextStep"
                        )
                    }
                }
            }
            adapter.onRecovered(attempt)
            return true
        } catch (cancelled: CancellationException) {
            adapter.onCancelPending()
            throw cancelled
        } catch (silent: SilentRecoveryException) {
            silentRetriesUsed++
            escalateLink = silent.escalateLinkNext
            lastFailure = silent.message
            adapter.onSilentAttempt(attempt, silent.message.orEmpty())
            if (!silent.escalateLinkNext) {
                // Non-droppable links (or background P2P) keep the standard retry settle;
                // escalated P2P rebuilds apply their own settle right after dropping the group.
                adapter.delayRetry()
            }
        } catch (failure: Throwable) {
            val detail = failure.message ?: failure.javaClass.simpleName
            lastFailure = detail
            adapter.onAttemptFailed(attempt, detail)
            adapter.delayRetry()
        }
    }
    adapter.onCancelPending()
    if (!adapter.isStopping()) {
        adapter.onTimedOut(attempt, lastFailure)
    }
    return false
}
