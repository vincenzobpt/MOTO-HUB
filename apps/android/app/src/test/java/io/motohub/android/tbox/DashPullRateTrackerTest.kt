// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DashPullRateTrackerTest {
    @Test
    fun `returns null until a full measurement window has elapsed`() {
        val tracker = DashPullRateTracker(minWindowMillis = 1_000L, staleAfterMillis = 10_000L)

        tracker.recordSample(totalPulls = 1L, nowMs = 1_000L)
        assertNull(tracker.currentRate(1_000L))

        tracker.recordSample(totalPulls = 15L, nowMs = 1_500L)
        assertNull(tracker.currentRate(1_500L))

        tracker.recordSample(totalPulls = 31L, nowMs = 2_000L)
        val rate = requireNotNull(tracker.currentRate(2_000L))
        assertEquals(30.0f, rate, 0.05f)
    }

    @Test
    fun `measures a slow-polling dashboard accurately across progress intervals`() {
        val tracker = DashPullRateTracker(minWindowMillis = 1_000L, staleAfterMillis = 10_000L)

        tracker.recordSample(totalPulls = 1L, nowMs = 10_000L)
        tracker.recordSample(totalPulls = 30L, nowMs = 12_500L)

        val rate = requireNotNull(tracker.currentRate(13_000L))
        assertEquals(11.6f, rate, 0.05f)
    }

    @Test
    fun `expires stale readings so a stalled link never locks in a bogus pull rate`() {
        val tracker = DashPullRateTracker(minWindowMillis = 1_000L, staleAfterMillis = 10_000L)

        tracker.recordSample(totalPulls = 1L, nowMs = 1_000L)
        tracker.recordSample(totalPulls = 25L, nowMs = 2_000L)
        assertNotNull(tracker.currentRate(12_000L))
        assertNull(tracker.currentRate(12_001L))
    }

    @Test
    fun `resets cleanly on counter regression or explicit reset`() {
        val tracker = DashPullRateTracker(minWindowMillis = 1_000L, staleAfterMillis = 10_000L)

        tracker.recordSample(totalPulls = 10L, nowMs = 1_000L)
        tracker.recordSample(totalPulls = 40L, nowMs = 2_000L)
        assertEquals(30.0f, requireNotNull(tracker.currentRate(2_000L)), 0.05f)

        tracker.recordSample(totalPulls = 1L, nowMs = 3_000L)
        assertNull(tracker.currentRate(3_000L))

        tracker.recordSample(totalPulls = 21L, nowMs = 4_000L)
        assertEquals(20.0f, requireNotNull(tracker.currentRate(4_000L)), 0.05f)

        tracker.reset()
        assertNull(tracker.currentRate(4_000L))
    }
}