// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import io.motohub.android.tbox.DashBluetoothSearch.Sighting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashBluetoothSearchTest {

    private fun seen(
        address: String,
        name: String? = null,
        rssi: Int? = -60,
        bonded: Boolean = false,
        connectable: Boolean = true
    ) = Sighting(address, name, rssi, bonded, connectable)

    @Test
    fun `the KTEY dash behind a Carbit QR is recognised by address and by name`() {
        assertTrue(DashBluetoothSearch.isOwnDash(seen("40:D9:32:F3:FA:AB"), "EC32F3FAAB"))
        assertTrue(DashBluetoothSearch.isOwnDash(seen("5A:00:11:22:33:44", "KTEY_F3FAAB_LE"), "EC32F3FAAB"))
    }

    @Test
    fun `an S350 is recognised although its QR prints another first byte`() {
        assertTrue(DashBluetoothSearch.isOwnDash(seen("DD:0D:30:17:38:D4"), "EC301738D4"))
    }

    @Test
    fun `another dash or another device is not this motorcycle`() {
        assertFalse(DashBluetoothSearch.isOwnDash(seen("40:D9:5A:1E:55:BE", "KTEY_1E55BF_LE"), "EC32F3FAAB"))
        assertFalse(DashBluetoothSearch.isOwnDash(seen("5A:00:11:22:33:44", "Buds F3FAAB"), "EC32F3FAAB"))
        assertFalse(DashBluetoothSearch.isOwnDash(seen("5A:00:11:22:33:44"), ""))
    }

    @Test
    fun `names seen in field logs look like a dash and everyday ones do not`() {
        listOf("KTEY_F3FAAB_LE", "EC_DC0D308C2CE0", "EC301738D4", "KY05E619", "DY266F98", "ZT85E25F", "CFMOTO-LE-99AB7B")
            .forEach { assertTrue(it, DashBluetoothSearch.looksLikeDash(it)) }
        listOf(null, "", "ECHO Dot", "OBDII", "BlingRemote", "Galaxy Watch")
            .forEach { assertFalse("$it", DashBluetoothSearch.looksLikeDash(it)) }
    }

    @Test
    fun `this motorcycle comes first, then dashes, then strangers by signal, and a recovery asks only for it`() {
        val own = seen("40:D9:32:F3:FA:AB", "KTEY_F3FAAB_LE", rssi = null, bonded = true)
        val dash = seen("DD:0D:30:05:E3:81", "KY05E381", rssi = -75)
        val near = seen("11:11:11:11:11:11", rssi = -50)
        val far = seen("22:22:22:22:22:22", rssi = -70)
        val all = listOf(far, near, dash, own)

        assertEquals(listOf(own, dash, near, far), DashBluetoothSearch.rank(all, "EC32F3FAAB", ownDashOnly = false))
        assertEquals(listOf(own), DashBluetoothSearch.rank(all, "EC32F3FAAB", ownDashOnly = true))
    }

    @Test
    fun `the rider's own devices, faint ones and those that refuse connections are never asked`() {
        val all = listOf(
            seen("11:11:11:11:11:11", "Headphones", bonded = true),
            seen("22:22:22:22:22:22", rssi = -95),
            seen("33:33:33:33:33:33", connectable = false),
            seen("55:55:55:55:55:55", "KTEY_1E55BF_LE", rssi = -90),
            // Another motorcycle paired in the past and not here now.
            seen("44:44:44:44:44:44", "KY05E381", rssi = null, bonded = true)
        )

        assertTrue(DashBluetoothSearch.rank(all, "EC32F3FAAB", ownDashOnly = false).isEmpty())
    }

    @Test
    fun `this motorcycle is asked even when it says it accepts no connection`() {
        val own = seen("40:D9:32:F3:FA:AB", "KTEY_F3FAAB_LE", connectable = false)

        assertEquals(listOf(own), DashBluetoothSearch.rank(listOf(own), "EC32F3FAAB", ownDashOnly = false))
    }

    @Test
    fun `a motorcycle that already connected without the search never gets to it`() {
        assertFalse(DashBluetoothSearch.appliesTo(connectedBefore = true, foundBySearch = false))
        assertTrue(DashBluetoothSearch.appliesTo(connectedBefore = false, foundBySearch = false))
        assertTrue(DashBluetoothSearch.appliesTo(connectedBefore = true, foundBySearch = true))
    }

    @Test
    fun `others are asked only after a scan that heard nothing, and never with a hotspot up`() {
        val silence = DashNotHeardException("No dashboard answered over Bluetooth.")

        assertTrue(DashBluetoothSearch.asksNearby(silence, hostsNetwork = false))
        assertFalse(DashBluetoothSearch.asksNearby(silence, hostsNetwork = true))
        assertFalse(DashBluetoothSearch.asksNearby(null, hostsNetwork = false))
        assertFalse(DashBluetoothSearch.asksNearby(IllegalStateException("The dashboard closed the link."), hostsNetwork = false))
        assertFalse(DashBluetoothSearch.asksNearby(EcBtpNetLink.DashAnsweredFailure(silence), hostsNetwork = false))
    }

    @Test
    fun `only this motorcycle changes family, and not in the middle of a ride`() {
        assertTrue(DashBluetoothSearch.switchesToEyLink(ownDash = true, recovering = false))
        assertFalse(DashBluetoothSearch.switchesToEyLink(ownDash = false, recovering = false))
        assertFalse(DashBluetoothSearch.switchesToEyLink(ownDash = true, recovering = true))
    }

    @Test
    fun `a crowded car park is capped`() {
        val crowd = (10..40).map { seen("11:11:11:11:11:$it", rssi = -it) }

        assertEquals(
            DashBluetoothSearch.MAX_CANDIDATES,
            DashBluetoothSearch.rank(crowd, "EC32F3FAAB", ownDashOnly = false).size
        )
    }
}
