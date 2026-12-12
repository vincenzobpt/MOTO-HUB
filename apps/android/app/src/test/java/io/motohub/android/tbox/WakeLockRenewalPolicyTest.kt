// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeLockRenewalPolicyTest {

    @Test
    fun `does not request renewal before acquire or after release`() {
        val policy = WakeLockRenewalPolicy(
            leaseDurationMillis = 4_000L,
            renewAfterMillis = 3_000L
        )

        assertFalse(policy.shouldRenew(10_000L))

        policy.onAcquired(1_000L)
        policy.onReleased()
        assertFalse(policy.shouldRenew(10_000L))
    }

    @Test
    fun `requests renewal once the renewal threshold elapses`() {
        val policy = WakeLockRenewalPolicy(
            leaseDurationMillis = 4_000L,
            renewAfterMillis = 3_000L
        )

        policy.onAcquired(1_000L)
        assertFalse(policy.shouldRenew(3_999L))
        assertTrue(policy.shouldRenew(4_000L))
    }

    @Test
    fun `re-acquiring resets the renewal window for multi-hour rides`() {
        val policy = WakeLockRenewalPolicy(
            leaseDurationMillis = 4_000L,
            renewAfterMillis = 3_000L
        )

        policy.onAcquired(1_000L)
        assertTrue(policy.shouldRenew(4_500L))

        policy.onAcquired(4_500L)
        assertFalse(policy.shouldRenew(7_499L))
        assertTrue(policy.shouldRenew(7_500L))
    }

    @Test
    fun `handles non-advancing or earlier timestamps without triggering early renewal`() {
        val policy = WakeLockRenewalPolicy(
            leaseDurationMillis = 4_000L,
            renewAfterMillis = 3_000L
        )

        policy.onAcquired(5_000L)
        assertFalse(policy.shouldRenew(5_000L))
        assertTrue(!policy.shouldRenew(4_000L))
    }
}