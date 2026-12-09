// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.net

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WifiJoinHoldTest {
    @Test
    fun heldOnlyWhileTheBlockRunsEvenWhenItThrows() = runBlocking {
        assertFalse(WifiJoinHold.isHeld)
        try {
            WifiJoinHold.hold {
                assertTrue(WifiJoinHold.isHeld)
                throw IOException("Software caused connection abort")
            }
            fail("the failure must reach the caller")
        } catch (_: IOException) {
        }
        // A held flag left behind would keep every motorcycle join refused until the process dies.
        assertFalse(WifiJoinHold.isHeld)
    }

    @Test
    fun countsDeferredJoinsPerHoldAndLogsTheFirstOnly() = runBlocking {
        WifiJoinHold.hold {
            assertTrue(WifiJoinHold.noteDeferredJoin())
            assertFalse(WifiJoinHold.noteDeferredJoin())
            assertEquals(2, WifiJoinHold.deferredJoins())
        }
        WifiJoinHold.hold { assertEquals(0, WifiJoinHold.deferredJoins()) }
    }
}
