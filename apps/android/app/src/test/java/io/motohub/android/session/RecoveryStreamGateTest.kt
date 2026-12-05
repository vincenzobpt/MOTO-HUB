// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.session

import io.motohub.android.tbox.TBoxHotspotScan
import io.motohub.android.tbox.TBoxLink
import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryStreamGateTest {
    @Test
    fun `skips post-recovery wait when the dashboard never sent STREAM_START initially`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.beginRecoveryAttempt()

        val outcome = gate.awaitStreamStart(timeoutMillis = 500L)
        assertEquals(RecoveryStreamOutcome.Skipped, outcome)
    }

    @Test
    fun `returns Started immediately when STREAM_START arrives during transport start`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.onStreamStarted()

        gate.beginRecoveryAttempt()
        gate.onStreamStarted()

        val outcome = gate.awaitStreamStart(timeoutMillis = 500L)
        assertEquals(RecoveryStreamOutcome.Started, outcome)
    }

    @Test
    fun `returns Started when STREAM_START arrives asynchronously within timeout`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.onStreamStarted()
        gate.beginRecoveryAttempt()

        val emitter = launch {
            delay(40L)
            gate.onStreamStarted()
        }
        val outcome = gate.awaitStreamStart(timeoutMillis = 1_000L)
        emitter.join()

        assertEquals(RecoveryStreamOutcome.Started, outcome)
    }

    @Test
    fun `returns TimedOut on a silent black-screen recovery with no STREAM_START`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.onStreamStarted()
        gate.beginRecoveryAttempt()

        val outcome = gate.awaitStreamStart(timeoutMillis = 60L)
        assertEquals(RecoveryStreamOutcome.TimedOut, outcome)
    }

    @Test
    fun `aborts immediately when the recovered transport fails before STREAM_START`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.onStreamStarted()
        gate.beginRecoveryAttempt()

        val emitter = launch {
            delay(30L)
            gate.onTransportFailed("The T-Box ended the session.")
        }
        val outcome = gate.awaitStreamStart(timeoutMillis = 5_000L)
        emitter.join()

        assertEquals(
            RecoveryStreamOutcome.TransportFailed("The T-Box ended the session."),
            outcome
        )
    }

    @Test
    fun `cancelPending preserves dashboard capability while resetSession clears it`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.onStreamStarted()
        gate.beginRecoveryAttempt()
        gate.cancelPending()

        gate.beginRecoveryAttempt()
        assertEquals(RecoveryStreamOutcome.TimedOut, gate.awaitStreamStart(timeoutMillis = 50L))

        gate.resetSession()
        gate.beginRecoveryAttempt()
        assertEquals(RecoveryStreamOutcome.Skipped, gate.awaitStreamStart(timeoutMillis = 50L))
    }

    @Test
    fun `escalated recovery drops only a locally owned Wi-Fi Direct link`() {
        val localIp = InetAddress.getByName("192.168.49.2") as Inet4Address
        val gatewayIp = InetAddress.getByName("192.168.49.1") as Inet4Address
        val localP2p = TBoxLink.WifiDirect(
            bindIp = localIp,
            gatewayIp = gatewayIp,
            leaveGroup = {},
            formedElsewhere = false
        )
        val handedOverP2p = TBoxLink.WifiDirect(
            bindIp = localIp,
            gatewayIp = gatewayIp,
            leaveGroup = {},
            formedElsewhere = true
        )
        val hotspot = TBoxLink.PhoneHotspot(
            TBoxHotspotScan.Subnet(
                interfaceName = "wlan2",
                localAddress = localIp,
                prefixLength = 24
            )
        )

        assertFalse(shouldDropLinkOnEscalatedRecovery(localP2p, escalateLink = false))
        assertTrue(shouldDropLinkOnEscalatedRecovery(localP2p, escalateLink = true))
        assertFalse(shouldDropLinkOnEscalatedRecovery(handedOverP2p, escalateLink = true))
        assertFalse(shouldDropLinkOnEscalatedRecovery(hotspot, escalateLink = true))
        assertFalse(shouldDropLinkOnEscalatedRecovery(null, escalateLink = true))
    }
}