// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryLoopGuardTest {
    @Test
    fun `caps consecutive recoveries when no frames are accepted`() {
        var now = 1_000L
        val guard = RecoveryLoopGuard(
            maxConsecutiveRecoveries = 2,
            minAcceptedFramesToReset = 10,
            minStableStreamingMillis = 15_000L,
            clock = { now }
        )

        assertTrue(guard.tryBeginRecovery())
        assertEquals(1, guard.consecutiveRecoveries())
        assertTrue(guard.tryBeginRecovery())
        assertEquals(2, guard.consecutiveRecoveries())
        assertFalse(guard.tryBeginRecovery())
        assertEquals(2, guard.consecutiveRecoveries())
    }

    @Test
    fun `short burst of many frames below the time window does not reset the cap`() {
        var now = 1_000L
        val guard = RecoveryLoopGuard(
            maxConsecutiveRecoveries = 2,
            minAcceptedFramesToReset = 10,
            minStableStreamingMillis = 15_000L,
            clock = { now }
        )

        // Simulates a link that accepts 3 seconds of 30fps video after each recovery before wedging again.
        assertTrue(guard.tryBeginRecovery())
        repeat(90) {
            guard.onFrameAccepted()
            now += 33L
        }
        assertEquals(1, guard.consecutiveRecoveries())

        assertTrue(guard.tryBeginRecovery())
        repeat(90) {
            guard.onFrameAccepted()
            now += 33L
        }
        assertEquals(2, guard.consecutiveRecoveries())

        assertFalse(guard.tryBeginRecovery())
    }

    @Test
    fun `long time span with too few frames does not reset the cap`() {
        var now = 1_000L
        val guard = RecoveryLoopGuard(
            maxConsecutiveRecoveries = 2,
            minAcceptedFramesToReset = 10,
            minStableStreamingMillis = 15_000L,
            clock = { now }
        )

        assertTrue(guard.tryBeginRecovery())
        guard.onFrameAccepted()
        now += 20_000L
        guard.onFrameAccepted()
        assertEquals(1, guard.consecutiveRecoveries())
    }

    @Test
    fun `sustained accepted frames over the stable window reset the consecutive recovery counter`() {
        var now = 1_000L
        val guard = RecoveryLoopGuard(
            maxConsecutiveRecoveries = 2,
            minAcceptedFramesToReset = 10,
            minStableStreamingMillis = 15_000L,
            clock = { now }
        )

        assertTrue(guard.tryBeginRecovery())
        assertTrue(guard.tryBeginRecovery())
        assertEquals(2, guard.consecutiveRecoveries())

        // 14s is not enough yet, even with plenty of frames.
        repeat(15) {
            guard.onFrameAccepted()
            now += 1_000L
        }
        assertEquals(2, guard.consecutiveRecoveries())

        // Reaching 15s elapsed since the first accepted frame resets the counter.
        guard.onFrameAccepted()
        assertEquals(0, guard.consecutiveRecoveries())

        assertTrue(guard.tryBeginRecovery())
        assertEquals(1, guard.consecutiveRecoveries())
    }

    @Test
    fun `starting a new recovery clears partial accepted frame and time progress`() {
        var now = 1_000L
        val guard = RecoveryLoopGuard(
            maxConsecutiveRecoveries = 2,
            minAcceptedFramesToReset = 5,
            minStableStreamingMillis = 15_000L,
            clock = { now }
        )

        assertTrue(guard.tryBeginRecovery())
        repeat(10) {
            guard.onFrameAccepted()
            now += 1_000L
        }
        assertEquals(1, guard.consecutiveRecoveries())

        // Second recovery must start a fresh 15s window rather than inheriting the earlier timestamp.
        assertTrue(guard.tryBeginRecovery())
        repeat(10) {
            guard.onFrameAccepted()
            now += 1_000L
        }
        assertEquals(2, guard.consecutiveRecoveries())
        assertFalse(guard.tryBeginRecovery())
    }

    @Test
    fun `reset restores full budget for a new session`() {
        var now = 1_000L
        val guard = RecoveryLoopGuard(
            maxConsecutiveRecoveries = 2,
            minAcceptedFramesToReset = 5,
            minStableStreamingMillis = 15_000L,
            clock = { now }
        )

        assertTrue(guard.tryBeginRecovery())
        assertTrue(guard.tryBeginRecovery())
        assertFalse(guard.tryBeginRecovery())

        guard.reset()

        assertEquals(0, guard.consecutiveRecoveries())
        assertTrue(guard.tryBeginRecovery())
    }
}
