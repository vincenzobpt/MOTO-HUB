// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.session

/**
 * Caps consecutive mirroring recoveries that fail to restore video delivery.
 *
 * The 120s deadline in [ProjectionSessionService] bounds a single recovery job, not the number of
 * back-to-back recoveries in one session. A dashboard that reconnects its control session cleanly
 * while continuing to refuse video would otherwise loop indefinitely (~3s of frame rejections ->
 * recovery "succeeds" -> ~3s of rejections again) while reporting Streaming on a black screen.
 *
 * Each recovery consumes one slot from [maxConsecutiveRecoveries]; the counter resets only once
 * the recovered transport has accepted at least [minAcceptedFramesToReset] frames (above small
 * transport send-queue depths, so a stalled socket that buffers a couple of frames before
 * rejecting cannot defeat the cap).
 */
class RecoveryLoopGuard(
    val maxConsecutiveRecoveries: Int = DEFAULT_MAX_CONSECUTIVE_RECOVERIES,
    val minAcceptedFramesToReset: Long = DEFAULT_MIN_ACCEPTED_FRAMES_TO_RESET
) {
    private val lock = Any()
    private var consecutiveRecoveries = 0
    private var acceptedSinceLastRecovery = 0L

    /** Resets all counters for a new mirroring session. */
    fun reset() {
        synchronized(lock) {
            consecutiveRecoveries = 0
            acceptedSinceLastRecovery = 0L
        }
    }

    /**
     * Attempts to claim a recovery slot. Returns true if recovery may proceed, or false once
     * [maxConsecutiveRecoveries] have already run without delivering [minAcceptedFramesToReset]
     * accepted frames.
     */
    fun tryBeginRecovery(): Boolean = synchronized(lock) {
        if (consecutiveRecoveries >= maxConsecutiveRecoveries) {
            false
        } else {
            consecutiveRecoveries++
            acceptedSinceLastRecovery = 0L
            true
        }
    }

    /**
     * Records a video frame accepted by the transport. Once [minAcceptedFramesToReset] frames
     * have been accepted since the last recovery, the consecutive-recovery counter resets so
     * later unrelated hiccups on a long ride still get the full recovery budget.
     */
    fun onFrameAccepted() {
        synchronized(lock) {
            if (consecutiveRecoveries == 0) return
            acceptedSinceLastRecovery++
            if (acceptedSinceLastRecovery >= minAcceptedFramesToReset) {
                consecutiveRecoveries = 0
                acceptedSinceLastRecovery = 0L
            }
        }
    }

    fun consecutiveRecoveries(): Int = synchronized(lock) { consecutiveRecoveries }

    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_RECOVERIES = 2
        const val DEFAULT_MIN_ACCEPTED_FRAMES_TO_RESET = 10L
    }
}