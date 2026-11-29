// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies [AccessPointFallbackTracker]: consecutive-win counting, streak preservation when
 * profile persistence fails, synchronized failure resets, per-profile isolation, and concurrency.
 */
class AccessPointFallbackTrackerTest {

    @Test
    fun `counts wins below threshold without rewriting the profile`() {
        val store = AccessPointFallbackTestFactory.createStore()
        val tracker = AccessPointFallbackTestFactory.createTracker(threshold = 2)
        val saveCalls = AtomicInteger(0)

        val outcome = tracker.recordSuccess("bike-1", store) {
            saveCalls.incrementAndGet()
            null
        }

        assertEquals(AccessPointFallbackOutcome.Counted(streak = 1, threshold = 2), outcome)
        assertEquals(1, store.currentStreak("bike-1"))
        assertEquals(0, saveCalls.get())
    }

    @Test
    fun `rewrites on threshold and clears the streak only after persistence succeeds`() {
        val store = AccessPointFallbackTestFactory.createStore()
        val tracker = AccessPointFallbackTestFactory.createTracker(threshold = 2)
        var streakDuringSave = -1

        tracker.recordSuccess("bike-1", store) { null }
        val outcome = tracker.recordSuccess("bike-1", store) {
            streakDuringSave = store.currentStreak("bike-1")
            null
        }

        assertEquals(
            "streak must remain persisted until save completes so storage failures never drop evidence",
            2,
            streakDuringSave
        )
        assertSame(AccessPointFallbackOutcome.RewriteSucceeded, outcome)
        assertEquals(0, store.currentStreak("bike-1"))
    }

    /**
     * Regression test: resetting the streak before `MotorcycleProfileStore.save()` ran wiped out
     * the rider's accumulated wins whenever disk persistence failed.
     */
    @Test
    fun `preserves streak when persistence fails so the next win retries immediately`() {
        val store = AccessPointFallbackTestFactory.createStore()
        val tracker = AccessPointFallbackTestFactory.createTracker(threshold = 2)
        val diskError = IOException("disk full")
        val saveAttempts = AtomicInteger(0)

        assertEquals(
            AccessPointFallbackOutcome.Counted(1, 2),
            tracker.recordSuccess("bike-1", store) { null }
        )

        val failedOutcome = tracker.recordSuccess("bike-1", store) {
            saveAttempts.incrementAndGet()
            diskError
        }
        assertTrue(failedOutcome is AccessPointFallbackOutcome.RewriteFailed)
        assertSame(diskError, (failedOutcome as AccessPointFallbackOutcome.RewriteFailed).error)
        assertEquals("streak must not be cleared after a failed save", 2, store.currentStreak("bike-1"))

        val retryOutcome = tracker.recordSuccess("bike-1", store) {
            saveAttempts.incrementAndGet()
            null
        }
        assertSame(AccessPointFallbackOutcome.RewriteSucceeded, retryOutcome)
        assertEquals(2, saveAttempts.get())
        assertEquals(0, store.currentStreak("bike-1"))
    }

    @Test
    fun `releases in-flight guard and keeps streak when persistence throws unexpectedly`() {
        val store = AccessPointFallbackTestFactory.createStore(mapOf("bike-1" to 1))
        val tracker = AccessPointFallbackTestFactory.createTracker(threshold = 2)

        var threw = false
        try {
            tracker.recordSuccess("bike-1", store) {
                throw IllegalStateException("unexpected storage crash")
            }
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(2, store.currentStreak("bike-1"))

        // Subsequent attempt must not be stuck in RewriteInProgress.
        val nextOutcome = tracker.recordSuccess("bike-1", store) { null }
        assertSame(AccessPointFallbackOutcome.RewriteSucceeded, nextOutcome)
        assertEquals(0, store.currentStreak("bike-1"))
    }

    @Test
    fun `a failed access-point join resets the streak so only consecutive wins trigger rewrite`() {
        val store = AccessPointFallbackTestFactory.createStore()
        val tracker = AccessPointFallbackTestFactory.createTracker(threshold = 2)
        val saveCalls = AtomicInteger(0)

        tracker.recordSuccess("bike-1", store) {
            saveCalls.incrementAndGet()
            null
        }
        assertEquals(1, store.currentStreak("bike-1"))

        tracker.recordFailure("bike-1", store)
        assertEquals(0, store.currentStreak("bike-1"))

        val afterReset = tracker.recordSuccess("bike-1", store) {
            saveCalls.incrementAndGet()
            null
        }
        assertEquals(AccessPointFallbackOutcome.Counted(1, 2), afterReset)
        assertEquals(0, saveCalls.get())
    }

    @Test
    fun `streaks are tracked independently per motorcycle profile`() {
        val store = AccessPointFallbackTestFactory.createStore()
        val tracker = AccessPointFallbackTestFactory.createTracker(threshold = 2)

        tracker.recordSuccess("bike-a", store) { null }
        tracker.recordSuccess("bike-b", store) { null }
        tracker.recordFailure("bike-a", store)

        assertEquals(0, store.currentStreak("bike-a"))
        assertEquals(1, store.currentStreak("bike-b"))
        assertSame(
            AccessPointFallbackOutcome.RewriteSucceeded,
            tracker.recordSuccess("bike-b", store) { null }
        )
    }

    @Test
    fun `concurrent wins never lose updates and avoid duplicate concurrent rewrites`() {
        val store = AccessPointFallbackTestFactory.createStore()
        val tracker = AccessPointFallbackTestFactory.createTracker(threshold = 2)
        val saveEntered = CountDownLatch(1)
        val releaseSave = CountDownLatch(1)
        val firstBatchStart = CountDownLatch(1)
        val countedDone = CountDownLatch(1)
        val inProgressDone = CountDownLatch(2)
        val saveDone = CountDownLatch(1)
        val saveCalls = AtomicInteger(0)
        val outcomes = CopyOnWriteArrayList<AccessPointFallbackOutcome>()
        val executor = Executors.newFixedThreadPool(4)

        try {
            // Phase 1: two threads race from streak = 0; one must count 1/2 and the other must
            // cross threshold = 2 and block inside persistCorrection().
            repeat(2) {
                executor.execute {
                    firstBatchStart.await()
                    val result = tracker.recordSuccess("bike-race", store) {
                        saveCalls.incrementAndGet()
                        saveEntered.countDown()
                        releaseSave.await(5, TimeUnit.SECONDS)
                        null
                    }
                    outcomes += result
                    if (result is AccessPointFallbackOutcome.Counted) {
                        countedDone.countDown()
                    } else {
                        saveDone.countDown()
                    }
                }
            }

            firstBatchStart.countDown()
            assertTrue("one racing thread must reach persistence", saveEntered.await(5, TimeUnit.SECONDS))
            assertTrue("the other racing thread must complete as Counted", countedDone.await(5, TimeUnit.SECONDS))

            // Phase 2: two more threads arrive while persistence is deterministically in flight.
            repeat(2) {
                executor.execute {
                    try {
                        outcomes += tracker.recordSuccess("bike-race", store) {
                            saveCalls.incrementAndGet()
                            null
                        }
                    } finally {
                        inProgressDone.countDown()
                    }
                }
            }
            assertTrue("in-flight callers must return immediately", inProgressDone.await(5, TimeUnit.SECONDS))

            // Phase 3: let persistence finish and assert final state.
            releaseSave.countDown()
            assertTrue("persistence thread must complete", saveDone.await(5, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }

        assertEquals("disk rewrite must execute once while in flight", 1, saveCalls.get())
        assertEquals(1, outcomes.count { it === AccessPointFallbackOutcome.RewriteSucceeded })
        assertEquals(1, outcomes.count { it == AccessPointFallbackOutcome.Counted(1, 2) })
        assertEquals(2, outcomes.count { it === AccessPointFallbackOutcome.RewriteInProgress })
        assertEquals(0, store.currentStreak("bike-race"))
    }

    @Test
    fun `persistence runs outside the tracker lock so other profiles are not blocked during disk I-O`() {
        val store = AccessPointFallbackTestFactory.createStore(mapOf("bike-slow" to 1))
        val tracker = AccessPointFallbackTestFactory.createTracker(threshold = 2)
        val enteredDiskIo = CountDownLatch(1)
        val finishDiskIo = CountDownLatch(1)
        val otherProfileDone = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        try {
            executor.execute {
                tracker.recordSuccess("bike-slow", store) {
                    enteredDiskIo.countDown()
                    finishDiskIo.await(5, TimeUnit.SECONDS)
                    null
                }
            }

            assertTrue(enteredDiskIo.await(5, TimeUnit.SECONDS))

            executor.execute {
                val other = tracker.recordSuccess("bike-fast", store) { null }
                assertEquals(AccessPointFallbackOutcome.Counted(1, 2), other)
                otherProfileDone.countDown()
            }

            assertTrue(
                "another profile must proceed without waiting for disk I/O on bike-slow",
                otherProfileDone.await(5, TimeUnit.SECONDS)
            )
            finishDiskIo.countDown()
        } finally {
            executor.shutdownNow()
        }
    }
}
