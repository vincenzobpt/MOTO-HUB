// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneHostedP2pGroupTest {

    @Test
    fun `a foreign group is named to the rider`() {
        val message = PhoneHostedP2pGroup.ForeignGroupException("DIRECT-realme-9163").message.orEmpty()
        assertTrue(message, message.contains("\"DIRECT-realme-9163\""))
    }

    @Test
    fun `the vendor name is the prefix MotoFun hosts plus four digits`() {
        val name = PhoneHostedP2pGroup.vendorGroupName(java.util.Random(1))
        assertTrue(name, Regex("Easyconn_AP-[0-9]{4}").matches(name))
    }

    @Test
    fun `a name is swapped in place only when it is there once and the length matches`() {
        fun utf16(text: String) = text.toByteArray(Charsets.UTF_16LE)
        val bytes = byteArrayOf(16, 0, 0, 0) + utf16("DIRECT-MH-000000") + byteArrayOf(0, 0, 7, 7)
        assertArrayEquals(
            byteArrayOf(16, 0, 0, 0) + utf16("Easyconn_AP-0036") + byteArrayOf(0, 0, 7, 7),
            PhoneHostedP2pGroup.swapUtf16(bytes, "DIRECT-MH-000000", "Easyconn_AP-0036")
        )
        assertNull(PhoneHostedP2pGroup.swapUtf16(bytes, "DIRECT-MH-000000", "Easyconn_AP-36"))
        assertNull(PhoneHostedP2pGroup.swapUtf16(bytes + bytes, "DIRECT-MH-000000", "Easyconn_AP-0036"))
        assertNull(PhoneHostedP2pGroup.swapUtf16(bytes, "DIRECT-MH-111111", "Easyconn_AP-0036"))
    }
}
