// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.encoding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceFramePacerTest {
    @Test
    fun `first frame draws immediately and idle flush does nothing`() {
        val gate = FramePacerGate(maxFrameRate = 24)

        assertEquals(FramePacerAction.Idle, gate.onFlushTick(1_000_000L))
        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(1_000_000L))
        assertEquals(FramePacerAction.Idle, gate.onFlushTick(50_000_000L))
    }

    @Test
    fun `60Hz display input holds exact 24fps cadence via slot-aligned pacing`() {
        val gate = FramePacerGate(maxFrameRate = 24)
        var drawn = 0
        var coalesced = 0
        val stepNanos = 16_666_667L // 60 Hz display refresh
        var now = 1_000_000_000L

        repeat(60) {
            when (gate.onFrameAvailable(now)) {
                FramePacerAction.DrawNow -> drawn++
                is FramePacerAction.Coalesce -> coalesced++
                FramePacerAction.Idle -> Unit
            }
            now += stepNanos
        }

        // Advancing from the pacing slot instead of `now` keeps 60 Hz -> 24 fps at 24 fps
        // (3-2 pulldown) rather than drifting down to 20 fps.
        assertEquals(24, drawn)
        assertEquals(36, coalesced)
    }

    @Test
    fun `idle gap re-anchors pacing slot so resume does not burst catch-up frames`() {
        val gate = FramePacerGate(maxFrameRate = 24) // 41.67 ms interval
        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(0L))

        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(500_000_000L))
        assertTrue(gate.onFrameAvailable(516_000_000L) is FramePacerAction.Coalesce)
    }

    @Test
    fun `coalesced frame flushes once the pacing interval elapses and reschedules if early`() {
        val gate = FramePacerGate(maxFrameRate = 24) // 41.67 ms interval
        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(0L))

        val second = gate.onFrameAvailable(16_000_000L) // +16 ms
        assertTrue(second is FramePacerAction.Coalesce)
        assertEquals(26L, (second as FramePacerAction.Coalesce).flushInMillis)

        val earlyTick = gate.onFlushTick(30_000_000L)
        assertTrue(earlyTick is FramePacerAction.Coalesce)
        assertEquals(12L, (earlyTick as FramePacerAction.Coalesce).flushInMillis)

        assertEquals(FramePacerAction.DrawNow, gate.onFlushTick(42_000_000L))
        assertEquals(FramePacerAction.Idle, gate.onFlushTick(90_000_000L))
    }

    @Test
    fun `live setFrameCap lowers the drawn cadence and clamps out-of-range values`() {
        val gate = FramePacerGate(maxFrameRate = 24)
        gate.setFrameCap(60)
        assertEquals(24, gate.currentFrameCap())
        gate.setFrameCap(0)
        assertEquals(1, gate.currentFrameCap())

        gate.setFrameCap(12) // 83.33 ms interval
        assertEquals(12, gate.currentFrameCap())

        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(0L))
        assertTrue(gate.onFrameAvailable(50_000_000L) is FramePacerAction.Coalesce)
        assertEquals(FramePacerAction.DrawNow, gate.onFlushTick(84_000_000L))
    }

    @Test
    fun `droppedFrames counts overwritten frames without double-counting flushed frames`() {
        val gate = FramePacerGate(maxFrameRate = 24) // 41.67 ms interval
        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(0L))
        assertEquals(0L, gate.droppedFrames())

        assertTrue(gate.onFrameAvailable(16_000_000L) is FramePacerAction.Coalesce)
        assertEquals(0L, gate.droppedFrames())

        assertTrue(gate.onFrameAvailable(32_000_000L) is FramePacerAction.Coalesce)
        assertEquals(1L, gate.droppedFrames())

        assertEquals(FramePacerAction.DrawNow, gate.onFlushTick(42_000_000L))
        assertEquals(1L, gate.droppedFrames())

        assertTrue(gate.onFrameAvailable(58_000_000L) is FramePacerAction.Coalesce)
        assertEquals(1L, gate.droppedFrames())
        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(90_000_000L))
        assertEquals(2L, gate.droppedFrames())
    }

    @Test
    fun `draw failure tracker logs first failure, resets on success, and fails after N consecutive errors`() {
        val tracker = DrawFailureTracker(maxConsecutiveFailures = 3)

        assertEquals(DrawFailureOutcome.LOG_FIRST_FAILURE, tracker.onFailure())
        assertEquals(DrawFailureOutcome.CONTINUE, tracker.onFailure())
        assertEquals(2, tracker.consecutiveFailures())

        tracker.onSuccess()
        assertEquals(0, tracker.consecutiveFailures())

        assertEquals(DrawFailureOutcome.LOG_FIRST_FAILURE, tracker.onFailure())
        assertEquals(DrawFailureOutcome.CONTINUE, tracker.onFailure())
        assertEquals(DrawFailureOutcome.FAIL_SESSION, tracker.onFailure())
        assertEquals(DrawFailureOutcome.ALREADY_FAILED, tracker.onFailure())
    }
}