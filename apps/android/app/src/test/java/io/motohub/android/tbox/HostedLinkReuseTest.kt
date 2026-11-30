// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import io.motohub.android.session.MotorcycleProfile
import io.motohub.android.session.TBoxConnectionMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a recovery keeps the hotspot it has and when it connects from scratch. */
class HostedLinkReuseTest {
    private fun profile(mode: TBoxConnectionMode, modelId: String? = null) =
        MotorcycleProfile(ssid = "EC30266F98", password = "", connectionMode = mode, modelId = modelId)

    @Test
    fun `a Bluetooth-provisioned dash keeps the hotspot only on the first attempt`() {
        val ble = profile(TBoxConnectionMode.BLE_PROVISIONED)
        assertTrue(TBoxLinkResolver.reusesHostedLink(ble, 1))
        assertFalse(TBoxLinkResolver.reusesHostedLink(ble, 2))
        assertFalse(TBoxLinkResolver.reusesHostedLink(ble, 3))
    }

    @Test
    fun `a hotspot the rider hosts is always reused`() {
        assertTrue(TBoxLinkResolver.reusesHostedLink(profile(TBoxConnectionMode.PHONE_HOTSPOT), 3))
    }

    @Test
    fun `EyLink keeps its link for two attempts, then pairs again`() {
        val eyLink = profile(TBoxConnectionMode.BLE_PROVISIONED, EyLinkProtocol.PROVISIONING_MODEL_ID)
        assertTrue(TBoxLinkResolver.reusesHostedLink(eyLink, 1))
        assertTrue(TBoxLinkResolver.reusesHostedLink(eyLink, 2))
        assertFalse(TBoxLinkResolver.reusesHostedLink(eyLink, 3))
        assertFalse(TBoxLinkResolver.reusesHostedLink(eyLink, 4))
    }

    @Test
    fun `a mySPIN recovery runs the whole connect again, an access point is only rejoined`() {
        assertTrue(TBoxLinkResolver.reconnectsFromScratch(profile(TBoxConnectionMode.MYSPIN)))
        assertTrue(TBoxLinkResolver.reconnectsFromScratch(profile(TBoxConnectionMode.BLE_PROVISIONED)))
        assertFalse(TBoxLinkResolver.reconnectsFromScratch(profile(TBoxConnectionMode.ACCESS_POINT)))
    }
}
