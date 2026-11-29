// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies both [SessionConsumers] refcounting and the full [SessionRegistryState] lifecycle:
 * stale-handle rejection, session isolation for [SessionRegistryState.everClaimed], replacement
 * cleanup, and watchdog recovery link handover.
 */
class TBoxSessionRegistryClaimTest {
    private val consumers = SessionConsumers()

    @Test
    fun `the only holder releasing is the last one out`() {
        consumers.claim("ride-dashboard")

        assertTrue(consumers.releaseIsLast("ride-dashboard"))
    }

    @Test
    fun `a second holder keeps the session alive`() {
        consumers.claim("ride-dashboard")
        consumers.claim("android-auto")

        assertFalse(consumers.releaseIsLast("android-auto"))
        assertEquals("ride-dashboard", consumers.describe())
    }

    @Test
    fun `releasing a mode that never claimed does not free the session`() {
        consumers.claim("ride-dashboard")

        assertFalse(consumers.releaseIsLast("mirroring"))
    }

    @Test
    fun `claiming twice is idempotent so one release still frees the session`() {
        assertTrue(consumers.claim("android-auto"))
        assertFalse(consumers.claim("android-auto"))

        assertTrue(consumers.releaseIsLast("android-auto"))
    }

    @Test
    fun `a fresh session starts with no holders`() {
        consumers.claim("android-auto")
        consumers.clear()

        assertTrue(consumers.releaseIsLast("ride-dashboard"))
        assertEquals("", consumers.describe())
    }

    /**
     * What the AIDL connect guard asks before it takes the dash: a companion reconnecting on the
     * session it already holds is not a conflict, a mode inside Core is. Field log adb68a95
     * (2026-08-31) is the case where the question was never asked at all.
     */
    @Test
    fun `the companion's own claim does not count as somebody else holding the dash`() {
        consumers.claim("companion-app")

        assertEquals("", consumers.describeOthers("companion-app"))
    }

    @Test
    fun `a mode inside Core does count, even beside the companion's own claim`() {
        consumers.claim("companion-app")
        consumers.claim("android-auto")

        assertEquals("android-auto", consumers.describeOthers("companion-app"))
    }

    @Test
    fun `every other holder is named, in the order they claimed`() {
        consumers.claim("android-auto")
        consumers.claim("companion-app")
        consumers.claim("mirroring")

        assertEquals("android-auto, mirroring", consumers.describeOthers("companion-app"))
    }

    /**
     * Regression test for the stale-handle consumer-burning bug: releasing an older handle must
     * never remove the consumer from the currently active session.
     */
    @Test
    fun `releaseAndClear with a stale handle leaves the consumer on the current session`() {
        val registry = TBoxSessionTestFactory.createRegistryState()
        val session1 = TBoxSessionTestFactory.createHandle("session-1")
        val session2 = TBoxSessionTestFactory.createHandle("session-2")

        registry.install(session1.handle)
        assertEquals(ClaimOutcome.CLAIMED, registry.claim("android-auto"))
        assertEquals("android-auto", registry.activeConsumers())

        registry.install(session2.handle)
        assertEquals(ClaimOutcome.CLAIMED, registry.claim("android-auto"))
        assertEquals("android-auto", registry.activeConsumers())

        val staleOutcome = registry.releaseAndClear(
            consumer = "android-auto",
            handle = session1.handle,
            linkOf = TestSessionHandle::link
        )
        assertSame(ReleaseAndClearOutcome.StaleHandle, staleOutcome)
        assertSame(session2.handle, registry.current())
        assertEquals(
            "consumer must remain on the current session after stale handle release",
            "android-auto",
            registry.activeConsumers()
        )
        assertFalse(session1.isDisconnected)
        assertFalse(session2.isDisconnected)

        val validOutcome = registry.releaseAndClear(
            consumer = "android-auto",
            handle = session2.handle,
            linkOf = TestSessionHandle::link
        )
        assertTrue(validOutcome is ReleaseAndClearOutcome.Cleared)
        val cleared = validOutcome as ReleaseAndClearOutcome.Cleared
        assertSame(session2.handle, cleared.clearOutcome.clearedHandle)
        assertSame(session2.handle.link, cleared.clearOutcome.linkToDisconnect)
        cleared.clearOutcome.linkToDisconnect?.disconnect()
        assertTrue(session2.isDisconnected)
        assertNull(registry.current())
        assertEquals("", registry.activeConsumers())
    }

    /**
     * Regression test for [TBoxWireLadder] / [SessionRegistryState.everClaimed]: installing a new
     * session must reset `consumersSeen` so a subsequent mirroring session is never mistaken for an
     * Android Auto session.
     */
    @Test
    fun `install resets consumersSeen so everClaimed does not leak to the next session`() {
        val registry = TBoxSessionTestFactory.createRegistryState()
        val androidAutoSession = TBoxSessionTestFactory.createHandle("aa-session")
        val mirroringSession = TBoxSessionTestFactory.createHandle("mirror-session")

        registry.install(androidAutoSession.handle)
        registry.claim("android-auto")
        assertTrue(registry.everClaimed("android-auto"))

        // Teardown must keep everClaimed readable for RideDaemonTransport.fileLadderVerdict().
        val clearOutcome = registry.clear(
            handle = androidAutoSession.handle,
            retainLinkForRecovery = false,
            linkOf = TestSessionHandle::link
        )
        assertSame(androidAutoSession.handle, clearOutcome.clearedHandle)
        assertTrue(
            "everClaimed must stay true after clear() so teardown verdicts can read it",
            registry.everClaimed("android-auto")
        )

        // Installing a fresh session must wipe lifetime consumer history from the previous session.
        registry.install(mirroringSession.handle)
        registry.claim("mirroring")
        assertFalse(
            "Android Auto from an older session must not poison a new mirroring session",
            registry.everClaimed("android-auto")
        )
        assertTrue(registry.everClaimed("mirroring"))
    }

    @Test
    fun `replacing an active session via install drops previous consumers so ghost claims cannot block teardown`() {
        val registry = TBoxSessionTestFactory.createRegistryState()
        val session1 = TBoxSessionTestFactory.createHandle("session-1")
        val session2 = TBoxSessionTestFactory.createHandle("session-2")

        registry.install(session1.handle)
        registry.claim("ride-dashboard")
        assertEquals("ride-dashboard", registry.activeConsumers())

        // Direct replacement without an explicit clear() must start with a clean consumer set.
        registry.install(session2.handle)
        assertEquals("", registry.activeConsumers())
        assertEquals(ClaimOutcome.CLAIMED, registry.claim("android-auto"))
        assertEquals("android-auto", registry.activeConsumers())

        // Releasing android-auto must immediately clear session2 without being blocked by the old
        // ride-dashboard claim from session1.
        val outcome = registry.releaseAndClear(
            consumer = "android-auto",
            handle = session2.handle,
            linkOf = TestSessionHandle::link
        )
        assertTrue(outcome is ReleaseAndClearOutcome.Cleared)
        assertNull(registry.current())
    }

    @Test
    fun `watchdog recovery retains the link across clear and hands it over to the recovered install`() {
        val registry = TBoxSessionTestFactory.createRegistryState()
        val previous = TBoxSessionTestFactory.createHandle("before-recovery")
        val recovered = TBoxSessionTestFactory.createHandle("after-recovery")

        registry.install(previous.handle)
        registry.claim("android-auto")

        val clearForRecovery = registry.clear(
            handle = previous.handle,
            retainLinkForRecovery = true,
            linkOf = TestSessionHandle::link
        )
        assertSame(previous.handle, clearForRecovery.clearedHandle)
        assertNull("retained recovery link must not be disconnected", clearForRecovery.linkToDisconnect)
        assertNull(clearForRecovery.unclaimedRecoveryLink)
        assertNull(registry.current())
        assertEquals("", registry.activeConsumers())

        // Recovery installs the new handle and re-claims it; the retained link is handed over.
        registry.install(recovered.handle)
        assertEquals(ClaimOutcome.CLAIMED, registry.claim("android-auto"))
        assertSame(recovered.handle, registry.current())

        // Later ordinary clear disconnects only the recovered handle's link, never the handed-over one.
        val finalClear = registry.clear(
            handle = recovered.handle,
            retainLinkForRecovery = false,
            linkOf = TestSessionHandle::link
        )
        assertSame(recovered.handle.link, finalClear.linkToDisconnect)
        assertNull(finalClear.unclaimedRecoveryLink)
        assertFalse(previous.isDisconnected)
    }

    @Test
    fun `aborted watchdog recovery releases its retained link on the next ordinary teardown`() {
        val registry = TBoxSessionTestFactory.createRegistryState()
        val previous = TBoxSessionTestFactory.createHandle("aborted-recovery")

        registry.install(previous.handle)
        registry.claim("android-auto")
        registry.clear(
            handle = previous.handle,
            retainLinkForRecovery = true,
            linkOf = TestSessionHandle::link
        )

        val outcome = registry.releaseAndClear(
            consumer = "android-auto",
            handle = null,
            linkOf = TestSessionHandle::link
        )
        assertTrue(outcome is ReleaseAndClearOutcome.NoActiveSession)
        val unclaimed = (outcome as ReleaseAndClearOutcome.NoActiveSession).unclaimedRecoveryLink
        assertSame(previous.handle.link, unclaimed)
        unclaimed?.disconnect()
        assertEquals(1, previous.disconnectCount)

        // A second teardown must not receive the already-claimed recovery link again.
        val secondOutcome = registry.clear(
            handle = null,
            retainLinkForRecovery = false,
            linkOf = TestSessionHandle::link
        )
        assertNull(secondOutcome.unclaimedRecoveryLink)
    }

    @Test
    fun `multi-consumer session stays alive until the final holder releases the active handle`() {
        val registry = TBoxSessionTestFactory.createRegistryState()
        val session = TBoxSessionTestFactory.createHandle("shared-session")

        registry.install(session.handle)
        assertEquals(ClaimOutcome.CLAIMED, registry.claim("android-auto"))
        assertEquals(ClaimOutcome.CLAIMED, registry.claim("companion-app"))
        assertEquals("android-auto", registry.activeConsumersOtherThan("companion-app"))

        val firstRelease = registry.releaseAndClear(
            consumer = "android-auto",
            handle = session.handle,
            linkOf = TestSessionHandle::link
        )
        assertEquals(ReleaseAndClearOutcome.KeptAlive("companion-app"), firstRelease)
        assertSame(session.handle, registry.current())

        val secondRelease = registry.releaseAndClear(
            consumer = "companion-app",
            handle = session.handle,
            linkOf = TestSessionHandle::link
        )
        assertTrue(secondRelease is ReleaseAndClearOutcome.Cleared)
        assertNull(registry.current())
        assertTrue(registry.everClaimed("android-auto"))
        assertTrue(registry.everClaimed("companion-app"))
    }

    @Test
    fun `claiming with no active session is a no-op and does not record consumersSeen`() {
        val registry = TBoxSessionTestFactory.createRegistryState()

        assertEquals(ClaimOutcome.NO_ACTIVE_SESSION, registry.claim("android-auto"))
        assertEquals("", registry.activeConsumers())
        assertFalse(registry.everClaimed("android-auto"))
    }

    @Test
    fun `concurrent stale releases never interfere with an active session's consumers`() {
        val registry = TBoxSessionTestFactory.createRegistryState()
        val staleSession = TBoxSessionTestFactory.createHandle("stale")
        val liveSession = TBoxSessionTestFactory.createHandle("live")

        registry.install(staleSession.handle)
        registry.claim("android-auto")
        registry.install(liveSession.handle)
        registry.claim("android-auto")

        val threads = 8
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threads)
        val executor = Executors.newFixedThreadPool(threads)
        val unexpectedClears = AtomicInteger(0)

        try {
            repeat(threads) {
                executor.execute {
                    startGate.await()
                    try {
                        val outcome = registry.releaseAndClear(
                            consumer = "android-auto",
                            handle = staleSession.handle,
                            linkOf = TestSessionHandle::link
                        )
                        if (outcome !== ReleaseAndClearOutcome.StaleHandle) {
                            unexpectedClears.incrementAndGet()
                        }
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(5, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }

        assertEquals(0, unexpectedClears.get())
        assertSame(liveSession.handle, registry.current())
        assertEquals("android-auto", registry.activeConsumers())
    }
}
