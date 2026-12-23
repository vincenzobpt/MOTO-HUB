// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.session

import io.motohub.android.tbox.TBoxHotspotScan
import io.motohub.android.tbox.TBoxLink
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryStreamGateTest {
    private val localIp = InetAddress.getByName("192.168.49.2") as Inet4Address
    private val gatewayIp = InetAddress.getByName("192.168.49.1") as Inet4Address

    private fun localP2p(
        formedElsewhere: Boolean = false,
        releaseGroupOnDisconnect: Boolean = true
    ) = TBoxLink.WifiDirect(
        bindIp = localIp,
        gatewayIp = gatewayIp,
        leaveGroup = {},
        formedElsewhere = formedElsewhere,
        releaseGroupOnDisconnect = releaseGroupOnDisconnect
    )

    private fun hotspotLink() = TBoxLink.PhoneHotspot(
        TBoxHotspotScan.Subnet(
            interfaceName = "wlan2",
            localAddress = localIp,
            prefixLength = 24
        )
    )

    @Test
    fun `skips post-recovery wait when the dashboard never sent STREAM_START initially`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.beginRecoveryAttempt()

        val outcome = gate.awaitStreamActive(timeoutMillis = 500L)
        assertEquals(RecoveryStreamOutcome.Skipped, outcome)
    }

    @Test
    fun `returns Started immediately when STREAM_START arrives during transport start`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.onStreamStarted() // initial healthy session

        gate.beginRecoveryAttempt()
        gate.onStreamStarted() // emitted synchronously while start(host) ran

        val outcome = gate.awaitStreamActive(timeoutMillis = 500L)
        assertEquals(RecoveryStreamOutcome.Started, outcome)
    }

    @Test
    fun `returns Started when STREAM_START arrives asynchronously within timeout`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.onStreamStarted() // initial healthy session
        gate.beginRecoveryAttempt()

        val emitter = launch {
            delay(40L)
            gate.onStreamStarted()
        }
        val outcome = gate.awaitStreamActive(timeoutMillis = 1_000L)
        emitter.join()

        assertEquals(RecoveryStreamOutcome.Started, outcome)
    }

    @Test
    fun `returns PullsObserved immediately when dashboard is already pulling video without STREAM_START`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.onStreamStarted()
        gate.beginRecoveryAttempt()

        val outcome = gate.awaitStreamActive(
            timeoutMillis = 1_000L,
            hasStreamingEvidence = { true }
        )
        assertEquals(RecoveryStreamOutcome.PullsObserved, outcome)
    }

    @Test
    fun `returns PullsObserved when dashboard begins pulling video without re-sending STREAM_START`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.onStreamStarted()
        gate.beginRecoveryAttempt()
        val pulling = AtomicBoolean(false)

        val emitter = launch {
            delay(40L)
            pulling.set(true)
        }
        val outcome = gate.awaitStreamActive(
            timeoutMillis = 1_000L,
            pollIntervalMillis = 15L,
            hasStreamingEvidence = { pulling.get() }
        )
        emitter.join()

        assertEquals(RecoveryStreamOutcome.PullsObserved, outcome)
    }

    @Test
    fun `returns TimedOut on a silent black-screen recovery with no STREAM_START or pulls`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.onStreamStarted() // initial healthy session proved this dash sends STREAM_START
        gate.beginRecoveryAttempt()

        val outcome = gate.awaitStreamActive(
            timeoutMillis = 60L,
            pollIntervalMillis = 15L,
            hasStreamingEvidence = { false }
        )
        assertEquals(RecoveryStreamOutcome.TimedOut, outcome)
    }

    @Test
    fun `aborts immediately when the recovered transport or link fails before video resumes`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.onStreamStarted()
        gate.beginRecoveryAttempt()

        val emitter = launch {
            delay(30L)
            gate.onTransportFailed("The Wi-Fi Direct group with the dash was lost.")
        }
        val outcome = gate.awaitStreamActive(timeoutMillis = 5_000L)
        emitter.join()

        assertEquals(
            RecoveryStreamOutcome.TransportFailed("The Wi-Fi Direct group with the dash was lost."),
            outcome
        )
    }

    @Test
    fun `cancelPending preserves dashboard capability while resetSession clears it`() = runBlocking {
        val gate = RecoveryStreamGate()
        gate.onStreamStarted()
        gate.beginRecoveryAttempt()
        gate.cancelPending()

        // Next recovery attempt still knows this dashboard sends STREAM_START.
        gate.beginRecoveryAttempt()
        assertEquals(
            RecoveryStreamOutcome.TimedOut,
            gate.awaitStreamActive(timeoutMillis = 50L, pollIntervalMillis = 15L)
        )

        // A brand-new session starts fresh.
        gate.resetSession()
        gate.beginRecoveryAttempt()
        assertEquals(RecoveryStreamOutcome.Skipped, gate.awaitStreamActive(timeoutMillis = 50L))
    }

    @Test
    fun `escalated recovery drops only a releasable locally owned Wi-Fi Direct link with a visible window once`() {
        val releasableP2p = localP2p(formedElsewhere = false, releaseGroupOnDisconnect = true)
        val keptP2p = localP2p(formedElsewhere = false, releaseGroupOnDisconnect = false)
        val handedOverP2p = localP2p(formedElsewhere = true, releaseGroupOnDisconnect = true)
        val hotspot = hotspotLink()

        assertTrue(
            shouldDropLinkOnEscalatedRecovery(
                link = releasableP2p,
                escalateLink = true,
                hasVisibleWindow = true,
                alreadyEscalatedInRecovery = false
            )
        )
        assertFalse(
            shouldDropLinkOnEscalatedRecovery(
                link = releasableP2p,
                escalateLink = false,
                hasVisibleWindow = true,
                alreadyEscalatedInRecovery = false
            )
        )
        assertFalse(
            shouldDropLinkOnEscalatedRecovery(
                link = releasableP2p,
                escalateLink = true,
                hasVisibleWindow = false,
                alreadyEscalatedInRecovery = false
            )
        )
        assertFalse(
            shouldDropLinkOnEscalatedRecovery(
                link = releasableP2p,
                escalateLink = true,
                hasVisibleWindow = true,
                alreadyEscalatedInRecovery = true
            )
        )
        assertFalse(
            shouldDropLinkOnEscalatedRecovery(
                link = keptP2p,
                escalateLink = true,
                hasVisibleWindow = true,
                alreadyEscalatedInRecovery = false
            )
        )
        assertFalse(
            shouldDropLinkOnEscalatedRecovery(
                link = handedOverP2p,
                escalateLink = true,
                hasVisibleWindow = true,
                alreadyEscalatedInRecovery = false
            )
        )
        assertFalse(
            shouldDropLinkOnEscalatedRecovery(
                link = hotspot,
                escalateLink = true,
                hasVisibleWindow = true,
                alreadyEscalatedInRecovery = false
            )
        )
        assertFalse(
            shouldDropLinkOnEscalatedRecovery(
                link = null,
                escalateLink = true,
                hasVisibleWindow = true,
                alreadyEscalatedInRecovery = false
            )
        )
    }

    private data class RecordedReconnect(
        val attempt: Int,
        val dropLink: Boolean,
        val retainedLinkForClear: Boolean,
        val passedPreviousLinkToReacquire: Boolean
    )

    private class FakeRecoveryAdapter(
        private var link: TBoxLink?,
        private var visibleWindow: Boolean,
        private val outcomes: ArrayDeque<RecoveryStreamOutcome>,
        private val reconnectFailures: MutableMap<Int, Throwable> = mutableMapOf()
    ) : MirroringRecoveryAdapter {
        var now = 0L
        val reconnects = mutableListOf<RecordedReconnect>()
        val silentMessages = mutableListOf<String>()
        val failureMessages = mutableListOf<String>()
        var retryDelays = 0
        var pullsObservedCalls = 0
        var recoveredAttempt: Int? = null
        var keptSilentAttempt: Int? = null
        var timedOutAttempts: Int? = null
        var timedOutLastFailure: String? = null

        override fun isStopping(): Boolean = false
        override fun nowMillis(): Long = now
        override fun currentLink(): TBoxLink? = link
        override fun hasVisibleWindow(): Boolean = visibleWindow

        override suspend fun reconnectTransport(attempt: Int, dropLink: Boolean): TBoxLink? {
            reconnects += RecordedReconnect(
                attempt = attempt,
                dropLink = dropLink,
                retainedLinkForClear = !dropLink,
                passedPreviousLinkToReacquire = !dropLink
            )
            now += 1_000L
            reconnectFailures.remove(attempt)?.let { throw it }
            return link
        }

        override suspend fun awaitStreamActive(): RecoveryStreamOutcome {
            val outcome = outcomes.removeFirstOrNull() ?: RecoveryStreamOutcome.Started
            if (outcome == RecoveryStreamOutcome.TimedOut) now += 20_000L
            return outcome
        }

        override fun onPullsObservedWithoutStreamStart() {
            pullsObservedCalls++
        }

        override fun onRecovered(attempt: Int) {
            recoveredAttempt = attempt
        }

        override fun onAttemptFailed(attempt: Int, message: String) {
            failureMessages += message
        }

        override fun onSilentAttempt(attempt: Int, message: String) {
            silentMessages += message
        }

        override fun onKeptSilentSessionAfterRetry(attempt: Int) {
            keptSilentAttempt = attempt
        }

        override fun onCancelPending() = Unit

        override fun onTimedOut(attempts: Int, lastFailure: String?) {
            timedOutAttempts = attempts
            timedOutLastFailure = lastFailure
        }

        override suspend fun delayRetry() {
            retryDelays++
            now += 5_000L
        }
    }

    @Test
    fun `wiring escalates once with dropLink on foreground silent recovery and recovers when video resumes`() =
        runBlocking {
            val adapter = FakeRecoveryAdapter(
                link = localP2p(),
                visibleWindow = true,
                outcomes = ArrayDeque(
                    listOf(
                        RecoveryStreamOutcome.TimedOut,
                        RecoveryStreamOutcome.PullsObserved
                    )
                )
            )

            val recovered = runMirroringRecoveryLoop(
                giveUpMillis = 120_000L,
                streamStartTimeoutSeconds = 20L,
                adapter = adapter
            )

            assertTrue(recovered)
            assertEquals(2, adapter.recoveredAttempt)
            assertEquals(1, adapter.pullsObservedCalls)
            assertEquals(0, adapter.retryDelays)
            assertEquals(2, adapter.reconnects.size)
            assertFalse(adapter.reconnects[0].dropLink)
            assertTrue(adapter.reconnects[0].retainedLinkForClear)
            assertTrue(adapter.reconnects[0].passedPreviousLinkToReacquire)
            assertTrue(adapter.reconnects[1].dropLink)
            assertFalse(adapter.reconnects[1].retainedLinkForClear)
            assertFalse(adapter.reconnects[1].passedPreviousLinkToReacquire)
            assertTrue(adapter.silentMessages.single().contains("escalating to a fresh Wi-Fi Direct link"))
        }

    @Test
    fun `wiring keeps Wi-Fi Direct group and waits retry delay when app has no visible window`() =
        runBlocking {
            val adapter = FakeRecoveryAdapter(
                link = localP2p(),
                visibleWindow = false,
                outcomes = ArrayDeque(
                    listOf(
                        RecoveryStreamOutcome.TimedOut,
                        RecoveryStreamOutcome.Started
                    )
                )
            )

            val recovered = runMirroringRecoveryLoop(
                giveUpMillis = 120_000L,
                streamStartTimeoutSeconds = 20L,
                adapter = adapter
            )

            assertTrue(recovered)
            assertEquals(2, adapter.recoveredAttempt)
            assertEquals(1, adapter.retryDelays)
            assertEquals(2, adapter.reconnects.size)
            assertTrue(adapter.reconnects.all { !it.dropLink && it.retainedLinkForClear })
            assertTrue(adapter.silentMessages.single().contains("no visible window"))
        }

    @Test
    fun `wiring never drops link when keepWifiDirectAfterDisconnect is enabled`() = runBlocking {
        val adapter = FakeRecoveryAdapter(
            link = localP2p(releaseGroupOnDisconnect = false),
            visibleWindow = true,
            outcomes = ArrayDeque(
                listOf(
                    RecoveryStreamOutcome.TimedOut,
                    RecoveryStreamOutcome.Started
                )
            )
        )

        val recovered = runMirroringRecoveryLoop(
            giveUpMillis = 120_000L,
            streamStartTimeoutSeconds = 20L,
            adapter = adapter
        )

        assertTrue(recovered)
        assertEquals(1, adapter.retryDelays)
        assertTrue(adapter.reconnects.all { !it.dropLink })
        assertFalse(adapter.silentMessages.single().contains("escalating"))
    }

    @Test
    fun `wiring keeps retry delay on non-droppable hotspot links after a silent reconnect`() = runBlocking {
        val adapter = FakeRecoveryAdapter(
            link = hotspotLink(),
            visibleWindow = true,
            outcomes = ArrayDeque(
                listOf(
                    RecoveryStreamOutcome.TimedOut,
                    RecoveryStreamOutcome.Started
                )
            )
        )

        val recovered = runMirroringRecoveryLoop(
            giveUpMillis = 120_000L,
            streamStartTimeoutSeconds = 20L,
            adapter = adapter
        )

        assertTrue(recovered)
        assertEquals(2, adapter.reconnects.size)
        assertTrue(adapter.reconnects.all { !it.dropLink })
        assertEquals(1, adapter.retryDelays)
    }

    @Test
    fun `wiring escalates at most once and keeps a slow dash session open instead of looping until give-up`() =
        runBlocking {
            val adapter = FakeRecoveryAdapter(
                link = localP2p(),
                visibleWindow = true,
                outcomes = ArrayDeque(
                    listOf(
                        RecoveryStreamOutcome.TimedOut,
                        RecoveryStreamOutcome.TimedOut
                    )
                )
            )

            val recovered = runMirroringRecoveryLoop(
                giveUpMillis = 120_000L,
                streamStartTimeoutSeconds = 20L,
                adapter = adapter
            )

            assertFalse(recovered)
            assertEquals(null, adapter.recoveredAttempt)
            assertEquals(2, adapter.reconnects.size)
            assertEquals(1, adapter.reconnects.count { it.dropLink })
            assertEquals(2, adapter.keptSilentAttempt)
            assertEquals(null, adapter.timedOutAttempts)
        }

    @Test
    fun `wiring never reports a recovery when the dash stays silent twice in the background`() =
        runBlocking {
            val adapter = FakeRecoveryAdapter(
                link = localP2p(),
                visibleWindow = false,
                outcomes = ArrayDeque(
                    listOf(
                        RecoveryStreamOutcome.TimedOut,
                        RecoveryStreamOutcome.TimedOut
                    )
                )
            )

            val recovered = runMirroringRecoveryLoop(
                giveUpMillis = 120_000L,
                streamStartTimeoutSeconds = 20L,
                adapter = adapter
            )

            assertFalse(recovered)
            assertEquals(null, adapter.recoveredAttempt)
            assertEquals(2, adapter.keptSilentAttempt)
            assertTrue(adapter.reconnects.none { it.dropLink })
            assertEquals(null, adapter.timedOutAttempts)
        }

    @Test
    fun `wiring retries with delay on TransportFailed without counting it as a silent escalation`() =
        runBlocking {
            val adapter = FakeRecoveryAdapter(
                link = localP2p(),
                visibleWindow = true,
                outcomes = ArrayDeque(
                    listOf(
                        RecoveryStreamOutcome.TransportFailed("EOF"),
                        RecoveryStreamOutcome.Started
                    )
                )
            )

            val recovered = runMirroringRecoveryLoop(
                giveUpMillis = 120_000L,
                streamStartTimeoutSeconds = 20L,
                adapter = adapter
            )

            assertTrue(recovered)
            assertEquals(2, adapter.reconnects.size)
            assertTrue(adapter.reconnects.all { !it.dropLink })
            assertEquals(1, adapter.retryDelays)
            assertEquals(1, adapter.failureMessages.size)
            assertTrue(adapter.silentMessages.isEmpty())
        }
}
