// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The channel's Context-bound half is the Bluetooth link; which dash must not get it is decided here. */
class EcBtpClockChannelTest {

    @Test
    fun theFourFlavor51DashboardsGetTheTimeOverWifiOnly() {
        listOf("37504", "37524", "37516", "37512").forEach { channel ->
            assertTrue(channel, EcBtpClockChannel.wifiClockOnly("51", channel))
        }
    }

    @Test
    fun everyOtherDashboardKeepsTheBluetoothClockLink() {
        assertFalse(EcBtpClockChannel.wifiClockOnly("51", "37501"))
        assertFalse(EcBtpClockChannel.wifiClockOnly("65536", "37504"))
        assertFalse(EcBtpClockChannel.wifiClockOnly("simulator", "37504"))
    }

    /** A motorcycle's first session has no saved CLIENT_INFO yet. */
    @Test
    fun aDashboardNotSeenYetKeepsTheBluetoothClockLink() {
        assertFalse(EcBtpClockChannel.wifiClockOnly(null, null))
        assertFalse(EcBtpClockChannel.wifiClockOnly("51", null))
        assertFalse(EcBtpClockChannel.wifiClockOnly(null, "37504"))
    }

    /** CLIENT_INFO carries both fields as numbers on some firmware and as strings on others. */
    @Test
    fun theSavedClientInfoIsReadInNumberAndStringForm() {
        listOf(
            """{"flavor":51,"channel":37524}""",
            """{"flavor":"51","channel":"37524"}"""
        ).forEach { clientInfo ->
            val saved = decodeTBoxCapabilities(clientInfo.toByteArray())
            assertTrue(clientInfo, EcBtpClockChannel.wifiClockOnly(saved?.flavor, saved?.channel))
        }
    }
}
