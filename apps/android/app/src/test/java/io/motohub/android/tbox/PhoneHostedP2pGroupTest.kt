// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneHostedP2pGroupTest {

    @Test
    fun `a foreign group is named to the rider`() {
        val message = PhoneHostedP2pGroup.ForeignGroupException("DIRECT-realme-9163").message.orEmpty()
        assertTrue(message, message.contains("\"DIRECT-realme-9163\""))
    }
}
