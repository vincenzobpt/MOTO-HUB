// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.session

import io.motohub.android.tbox.TBoxLink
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
 * Only a locally owned Wi-Fi Direct group is safe to drop and rebuild here:
 * - A group formed by the companion app (`formedElsewhere`) cannot be re-formed by this process.
 * - A phone hotspot or infrastructure AP link is owned outside the session; retrying the PXC
 *   session on it must not tear down the underlying network.
 */
internal fun shouldDropLinkOnEscalatedRecovery(
    link: TBoxLink?,
    escalateLink: Boolean
): Boolean = escalateLink && link is TBoxLink.WifiDirect && !link.formedElsewhere

/** Raised when a recovered control connection stays silent without video past the gate window. */
internal class SilentRecoveryException(message: String) : IllegalStateException(message)