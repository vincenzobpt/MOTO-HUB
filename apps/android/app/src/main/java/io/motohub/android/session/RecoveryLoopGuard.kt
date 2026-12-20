// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.session

import android.os.SystemClock

/**
 * Caps consecutive mirroring recoveries that fail to restore sustained video delivery.
 *
 * The 120s deadline in [ProjectionSessionService] bounds a single recovery job, not the number of
 * back-to-back recoveries in one session. A dashboard that reconnects its control session cleanly
 * while continuing to refuse video — or wedging a few seconds after every recovery — would
 * otherwise loop indefinitely while reporting Streaming on a frozen or black screen.
 *
 * Each recovery consumes one slot from [maxConsecutiveRecoveries]; the counter resets only once
 * the recovered transport has accepted at least [minAcceptedFramesToReset] frames spanning at
 * least [minStableStreamingMillis] of continuous flow (defeating both small send-queue bursts and
 * links that wedge a few seconds after every recovery).
 */
class RecoveryLoopGuard(
    val maxConsecutiveRecoveries: Int = DEFAULT_MAX_CONSECUTIVE_RECOVERIES,
    val minAcceptedFramesToReset: Long = DEFAULT_MIN_ACCEPTED_FRAMES_TO_RESET,
    val minStableStreamingMillis: Long = DEFAULT_MIN_STABLE_STREAMING_MILLIS,
    private val clock: () -> Long = SystemClock::elapsedRealtime
) {
    private val lock = Any()
    private var consecutiveRecoveries = 0
    private var acceptedSinceLastRecovery = 0L
    private var firstAcceptedAtMillis = 0L

    /** Resets all counters for a new mirroring session. */
    fun reset() {
        synchronized(lock) {
            consecutiveRecoveries = 0
            acceptedSinceLastRecovery = 0L
            firstAcceptedAtMillis = 0L
        }
    }

    /**
     * Attempts to claim a recovery slot. Returns true if recovery may proceed, or false once
     * [maxConsecutiveRecoveries] have already run without restoring sustained video delivery.
     */
    fun tryBeginRecovery(): Boolean = synchronized(lock) {
        if (consecutiveRecoveries >= maxConsecutiveRecoveries) {
            false
        } else {
            consecutiveRecoveries++
            acceptedSinceLastRecovery = 0L
            firstAcceptedAtMillis = 0L
            true
        }
    }

    /**
     * Records a video frame accepted by the transport. Once frames have been accepted for at least
     * [minStableStreamingMillis] (and at least [minAcceptedFramesToReset] frames) since the last
     * recovery, the consecutive-recovery counter resets so later unrelated hiccups on a long ride
     * still get the full recovery budget.
     */
    fun onFrameAccepted() {
        synchronized(lock) {
            if (consecutiveRecoveries == 0) return
            val now = clock()
            if (acceptedSinceLastRecovery == 0L) {
                firstAcceptedAtMillis = now
            }
            acceptedSinceLastRecovery++
            if (
                acceptedSinceLastRecovery >= minAcceptedFramesToReset &&
                now - firstAcceptedAtMillis >= minStableStreamingMillis
            ) {
                consecutiveRecoveries = 0
                acceptedSinceLastRecovery = 0L
                firstAcceptedAtMillis = 0L
            }
        }
    }

    fun consecutiveRecoveries(): Int = synchronized(lock) { consecutiveRecoveries }

    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_RECOVERIES = 2
        const val DEFAULT_MIN_ACCEPTED_FRAMES_TO_RESET = 10L
        const val DEFAULT_MIN_STABLE_STREAMING_MILLIS = 15_000L
    }
}
