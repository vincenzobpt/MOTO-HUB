// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

/**
 * Estimates the dashboard's live video-poll cadence (polls/sec) from monotonic pull counts
 * forwarded by the transport daemon.
 *
 * [io.motohub.android.encoding.AdaptiveVideoPolicy.nextPullRateCap] uses this rate on congested
 * ticks so a dashboard that drains frames slower than the 12 fps floor (field log 8F15-E4D6-0243:
 * ~11.6 pulls/sec) is capped to what it can actually consume instead of overflowing endlessly.
 *
 * Samples are averaged over at least [minWindowMillis] so closely spaced native callbacks cannot
 * produce noisy spikes, and the reading expires back to null after [staleAfterMillis] without
 * progress so a stalled link never locks in a stale rate.
 */
internal class DashPullRateTracker(
    private val minWindowMillis: Long = DEFAULT_MIN_WINDOW_MS,
    private val staleAfterMillis: Long = DEFAULT_STALE_AFTER_MS
) {
    private var hasBaseline = false
    private var baselinePulls = 0L
    private var baselineAtMs = 0L
    private var lastSampleAtMs = 0L
    private var latestRate: Float? = null

    @Synchronized
    fun reset() {
        hasBaseline = false
        baselinePulls = 0L
        baselineAtMs = 0L
        lastSampleAtMs = 0L
        latestRate = null
    }

    @Synchronized
    fun recordSample(totalPulls: Long, nowMs: Long) {
        if (totalPulls < 0L) return
        if (!hasBaseline || totalPulls < baselinePulls || nowMs < baselineAtMs) {
            hasBaseline = true
            baselinePulls = totalPulls
            baselineAtMs = nowMs
            lastSampleAtMs = nowMs
            latestRate = null
            return
        }
        val deltaPulls = totalPulls - baselinePulls
        val elapsedMs = nowMs - baselineAtMs
        if (elapsedMs >= minWindowMillis) {
            if (deltaPulls > 0L) {
                latestRate = deltaPulls * 1_000f / elapsedMs.toFloat()
                lastSampleAtMs = nowMs
            }
            baselinePulls = totalPulls
            baselineAtMs = nowMs
        } else if (deltaPulls > 0L) {
            lastSampleAtMs = nowMs
        }
    }

    @Synchronized
    fun currentRate(nowMs: Long): Float? {
        val rate = latestRate ?: return null
        if (nowMs - lastSampleAtMs > staleAfterMillis) return null
        return rate
    }

    companion object {
        const val DEFAULT_MIN_WINDOW_MS = 1_000L
        const val DEFAULT_STALE_AFTER_MS = 10_000L
    }
}