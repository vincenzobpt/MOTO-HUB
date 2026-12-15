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
        val guard = RecoveryLoopGuard(maxConsecutiveRecoveries = 2, minAcceptedFramesToReset = 10)

        assertTrue(guard.tryBeginRecovery())
        assertEquals(1, guard.consecutiveRecoveries())
        assertTrue(guard.tryBeginRecovery())
        assertEquals(2, guard.consecutiveRecoveries())
        assertFalse(guard.tryBeginRecovery())
        assertEquals(2, guard.consecutiveRecoveries())
    }

    @Test
    fun `a few buffered frames below the threshold do not reset the cap`() {
        val guard = RecoveryLoopGuard(maxConsecutiveRecoveries = 2, minAcceptedFramesToReset = 10)

        assertTrue(guard.tryBeginRecovery())
        repeat(3) { guard.onFrameAccepted() }
        assertEquals(1, guard.consecutiveRecoveries())

        assertTrue(guard.tryBeginRecovery())
        repeat(9) { guard.onFrameAccepted() }
        assertEquals(2, guard.consecutiveRecoveries())

        assertFalse(guard.tryBeginRecovery())
    }

    @Test
    fun `sustained accepted frames reset the consecutive recovery counter`() {
        val guard = RecoveryLoopGuard(maxConsecutiveRecoveries = 2, minAcceptedFramesToReset = 5)

        assertTrue(guard.tryBeginRecovery())
        assertTrue(guard.tryBeginRecovery())
        assertEquals(2, guard.consecutiveRecoveries())

        repeat(5) { guard.onFrameAccepted() }
        assertEquals(0, guard.consecutiveRecoveries())

        assertTrue(guard.tryBeginRecovery())
        assertEquals(1, guard.consecutiveRecoveries())
    }

    @Test
    fun `starting a new recovery clears partial accepted frame progress`() {
        val guard = RecoveryLoopGuard(maxConsecutiveRecoveries = 2, minAcceptedFramesToReset = 5)

        assertTrue(guard.tryBeginRecovery())
        repeat(4) { guard.onFrameAccepted() }
        assertEquals(1, guard.consecutiveRecoveries())

        assertTrue(guard.tryBeginRecovery())
        repeat(4) { guard.onFrameAccepted() }
        assertEquals(2, guard.consecutiveRecoveries())
        assertFalse(guard.tryBeginRecovery())
    }

    @Test
    fun `reset restores full budget for a new session`() {
        val guard = RecoveryLoopGuard(maxConsecutiveRecoveries = 2, minAcceptedFramesToReset = 5)

        assertTrue(guard.tryBeginRecovery())
        assertTrue(guard.tryBeginRecovery())
        assertFalse(guard.tryBeginRecovery())

        guard.reset()

        assertEquals(0, guard.consecutiveRecoveries())
        assertTrue(guard.tryBeginRecovery())
    }
}