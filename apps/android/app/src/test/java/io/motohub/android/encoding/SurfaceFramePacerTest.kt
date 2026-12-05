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
    fun `60Hz display input is capped to 24fps instead of bursting into the encoder`() {
        val gate = FramePacerGate(maxFrameRate = 24)
        var drawn = 0
        var coalesced = 0
        val stepNanos = 16_666_667L
        var now = 1_000_000_000L

        repeat(60) {
            when (gate.onFrameAvailable(now)) {
                FramePacerAction.DrawNow -> drawn++
                is FramePacerAction.Coalesce -> coalesced++
                FramePacerAction.Idle -> Unit
            }
            now += stepNanos
        }

        assertTrue("Expected <= 24 drawn frames, got $drawn", drawn in 18..24)
        assertEquals(60 - drawn, coalesced)
    }

    @Test
    fun `coalesced frame flushes once the pacing interval elapses and reschedules if early`() {
        val gate = FramePacerGate(maxFrameRate = 24)
        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(0L))

        val second = gate.onFrameAvailable(16_000_000L)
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

        gate.setFrameCap(12)
        assertEquals(12, gate.currentFrameCap())

        assertEquals(FramePacerAction.DrawNow, gate.onFrameAvailable(0L))
        assertTrue(gate.onFrameAvailable(50_000_000L) is FramePacerAction.Coalesce)
        assertEquals(FramePacerAction.DrawNow, gate.onFlushTick(84_000_000L))
    }
}