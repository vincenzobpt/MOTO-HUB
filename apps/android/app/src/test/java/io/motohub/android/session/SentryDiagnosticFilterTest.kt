// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.session

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SentryDiagnosticFilterTest {
    @Test
    fun connectionFailuresStayOffSentryEvenWithTheirException() {
        assertFalse(isUnexpectedDiagnostic("TBOX", "T-Box AP connection failed.", null))
        assertFalse(isUnexpectedDiagnostic("WIFI", "Wi-Fi setup timed out after 30000ms", null))
        // The connection code carries the rider's message in an IllegalStateException.
        assertFalse(
            isUnexpectedDiagnostic(
                "NETWORK", "T-Box AP connection failed.", IllegalStateException("Bluetooth is off.")
            )
        )
        assertFalse(isUnexpectedDiagnostic("OBD", "OBD link lost: Broken pipe", IOException("Broken pipe")))
    }

    @Test
    fun crashesLibraryFailuresAndBugsGoOut() {
        assertTrue(isUnexpectedDiagnostic("CRASH", "Previous process ended unexpectedly.", null))
        assertTrue(isUnexpectedDiagnostic("TBOX", "RideDaemon fatal callback: 3 (EOF)", null))
        assertTrue(
            isUnexpectedDiagnostic(
                "UPDATES",
                "Update download failed after 3 attempt(s): Software caused connection abort; " +
                    "motorcycle Wi-Fi joins held off: 1.",
                null
            )
        )
        assertFalse(
            isUnexpectedDiagnostic(
                "UPDATES",
                "Unable to install 0.1.88: Software caused connection abort",
                java.net.SocketException("Software caused connection abort")
            )
        )
        assertTrue(isUnexpectedDiagnostic("TBOX", "EasyConn handshake failed.", IllegalStateException(NullPointerException())))
    }

    @Test
    fun oneIssuePerFailureNotPerMotorcycle() {
        val a = diagnosticFingerprint(
            "NETWORK",
            "T-Box AP connection failed.\njava.lang.IllegalStateException: The phone never joined CFMOTO-de8322: " +
                "Android did not associate to it within 30000ms.\n\tat bZ.case(SourceFile:371)"
        )
        val b = diagnosticFingerprint(
            "NETWORK",
            "T-Box AP connection failed.\nXH: The phone never joined A004DC0D3092A274: " +
                "Android did not associate to it within 41000ms.\n\tat qZ.c(SourceFile:12)"
        )
        assertEquals(a, b)
        assertEquals(
            diagnosticFingerprint("OBD", "Unable to open the Bluetooth link to 'OBDII'."),
            diagnosticFingerprint("OBD", "Unable to open the Bluetooth link to 'Vincenzo's Z Fold4'.")
        )
        assertNotEquals(a, diagnosticFingerprint("NETWORK", "T-Box AP connection failed.\nXH: Bluetooth is off."))
    }

    @Test
    fun eachReportOncePerDayUnderTheCap() {
        assertTrue(admitsToday("a", emptySet(), sentToday = 0, cap = 5))
        assertFalse(admitsToday("a", setOf("a"), sentToday = 1, cap = 5))
        assertTrue(admitsToday("b", setOf("a"), sentToday = 1, cap = 5))
        assertFalse(admitsToday("f", setOf("a", "b", "c", "d", "e"), sentToday = 5, cap = 5))
    }
}
