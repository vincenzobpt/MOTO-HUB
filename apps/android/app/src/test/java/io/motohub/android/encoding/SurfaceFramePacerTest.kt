// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.encoding

import io.motohub.android.i18n.MotoHubStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

        // After 500 ms idle, the first frame draws immediately and re-anchors the next slot.
        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(500_000_000L))
        // A frame 16 ms later must coalesce rather than drawing immediately to "catch up".
        assertTrue(gate.onFrameAvailable(516_000_000L) is FramePacerAction.Coalesce)
    }

    @Test
    fun `coalesced frame flushes once the pacing interval elapses and reschedules if early`() {
        val gate = FramePacerGate(maxFrameRate = 24) // 41.67 ms interval
        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(0L))

        val second = gate.onFrameAvailable(16_000_000L) // +16 ms
        assertTrue(second is FramePacerAction.Coalesce)
        assertEquals(26L, (second as FramePacerAction.Coalesce).flushInMillis)

        // Early tick at +30 ms still waits for the remaining ~12 ms.
        val earlyTick = gate.onFlushTick(30_000_000L)
        assertTrue(earlyTick is FramePacerAction.Coalesce)
        assertEquals(12L, (earlyTick as FramePacerAction.Coalesce).flushInMillis)

        // Tick once the full 41.67 ms interval passed draws the latched frame.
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
        // At +50 ms (which would draw under 24 fps), 12 fps still coalesces.
        assertTrue(gate.onFrameAvailable(50_000_000L) is FramePacerAction.Coalesce)
        // Once 84 ms has passed, the coalesced frame flushes.
        assertEquals(FramePacerAction.DrawNow, gate.onFlushTick(84_000_000L))
    }

    @Test
    fun `droppedFrames counts overwritten frames without double-counting flushed frames`() {
        val gate = FramePacerGate(maxFrameRate = 24) // 41.67 ms interval
        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(0L))
        assertEquals(0L, gate.droppedFrames())

        // Delayed but later flushed -> not dropped.
        assertTrue(gate.onFrameAvailable(16_000_000L) is FramePacerAction.Coalesce)
        assertEquals(0L, gate.droppedFrames())

        // Newer frame arrives before flush -> previous pending frame is overwritten (dropped = 1).
        assertTrue(gate.onFrameAvailable(32_000_000L) is FramePacerAction.Coalesce)
        assertEquals(1L, gate.droppedFrames())

        // Flushed once the interval elapses -> drawn, dropped remains 1.
        assertEquals(FramePacerAction.DrawNow, gate.onFlushTick(42_000_000L))
        assertEquals(1L, gate.droppedFrames())

        // Pending frame overwritten by a direct DrawNow after the interval elapses -> dropped = 2.
        assertTrue(gate.onFrameAvailable(58_000_000L) is FramePacerAction.Coalesce)
        assertEquals(1L, gate.droppedFrames())
        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(90_000_000L))
        assertEquals(2L, gate.droppedFrames())
    }

    @Test
    fun `draw failure tracker logs first failure, resets on success, and triggers direct fallback after N consecutive errors`() {
        val tracker = DrawFailureTracker(maxConsecutiveFailures = 3)

        assertEquals(DrawFailureOutcome.LOG_FIRST_FAILURE, tracker.onFailure())
        assertEquals(DrawFailureOutcome.CONTINUE, tracker.onFailure())
        assertEquals(2, tracker.consecutiveFailures())

        // A successful draw clears the streak.
        tracker.onSuccess()
        assertEquals(0, tracker.consecutiveFailures())

        // Now hit the full consecutive failure limit -> direct-surface fallback, once.
        assertEquals(DrawFailureOutcome.LOG_FIRST_FAILURE, tracker.onFailure())
        assertEquals(DrawFailureOutcome.CONTINUE, tracker.onFailure())
        assertEquals(DrawFailureOutcome.FALLBACK_TO_DIRECT, tracker.onFailure())
        assertEquals(DrawFailureOutcome.ALREADY_TRIGGERED, tracker.onFailure())
    }

    @Test
    fun `first frame watchdog triggers fallback once if no frame arrives`() {
        val watchdog = FirstFrameWatchdog()

        assertFalse(watchdog.hasFirstFrame())
        assertFalse(watchdog.hasTimedOut())

        // Timeout with zero drawn frames triggers fallback exactly once.
        assertTrue(watchdog.onTimeout())
        assertTrue(watchdog.hasTimedOut())
        assertFalse(watchdog.onTimeout())
    }

    @Test
    fun `first frame watchdog disarms permanently once a frame is drawn`() {
        val watchdog = FirstFrameWatchdog()

        assertTrue(watchdog.onFrameDrawn())
        assertTrue(watchdog.hasFirstFrame())
        // Subsequent draws do not re-trigger the first-frame transition.
        assertFalse(watchdog.onFrameDrawn())
        // Late timeout callback after a frame already rendered must not trigger fallback.
        assertFalse(watchdog.onTimeout())
        assertFalse(watchdog.hasTimedOut())
    }

    @Test
    fun `settings strings hash to the exact translation catalogue keys`() {
        assertEquals(
            "legacy_mirroring_frame_pacer_experimental_57177a0a",
            MotoHubStrings.keyFor("Mirroring frame pacer (experimental)")
        )
        assertEquals(
            "legacy_pace_mirroring_frames_through_gles_before_encodi_c6ad356d",
            MotoHubStrings.keyFor(
                "Pace mirroring frames through GLES before encoding so Power mode, thermal, and link caps apply to GOP streams"
            )
        )
    }
}
