// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TBoxStreamingLocksTest {

    private class FakeWifiLock(
        val tag: String,
        private val throwOnRelease: Boolean = false
    ) : ManagedWifiLock {
        override var isHeld: Boolean = false
        var acquireCalls: Int = 0
        var releaseCalls: Int = 0

        override fun acquire() {
            acquireCalls++
            isHeld = true
        }

        override fun release() {
            releaseCalls++
            if (throwOnRelease) {
                throw IllegalStateException("simulated wifi lock release error")
            }
            isHeld = false
        }
    }

    private class FakeCpuWakeLock(
        val tagSuffix: String,
        private val throwOnRelease: Boolean = false
    ) : ManagedCpuWakeLock {
        override var isHeld: Boolean = false
        val acquiredTimeouts = mutableListOf<Long>()
        var releaseCalls: Int = 0

        override fun acquire(timeoutMillis: Long) {
            acquiredTimeouts.add(timeoutMillis)
            isHeld = true
        }

        override fun release() {
            releaseCalls++
            if (throwOnRelease) {
                throw IllegalStateException("simulated wake lock release error")
            }
            isHeld = false
        }
    }

    private class FakeBackend(
        var throwOnLowLatencyCreate: Boolean = false,
        var throwOnCpuCreate: Boolean = false,
        var throwOnCpuRelease: Boolean = false,
        var throwOnLowLatencyRelease: Boolean = false
    ) : StreamingLockBackend {
        val lowLatencyLocks = mutableListOf<FakeWifiLock>()
        val highPerfLocks = mutableListOf<FakeWifiLock>()
        val cpuLocks = mutableListOf<FakeCpuWakeLock>()

        override fun createLowLatencyWifiLock(tag: String): ManagedWifiLock? {
            if (throwOnLowLatencyCreate) throw SecurityException("wifi lock denied")
            return FakeWifiLock(tag, throwOnRelease = throwOnLowLatencyRelease).also {
                lowLatencyLocks.add(it)
            }
        }

        override fun createHighPerformanceWifiLock(tag: String): ManagedWifiLock? {
            return FakeWifiLock(tag).also { highPerfLocks.add(it) }
        }

        override fun createCpuWakeLock(tagSuffix: String): ManagedCpuWakeLock? {
            if (throwOnCpuCreate) throw SecurityException("wake lock denied")
            return FakeCpuWakeLock(tagSuffix, throwOnRelease = throwOnCpuRelease).also {
                cpuLocks.add(it)
            }
        }
    }

    @Test
    fun `acquire acquires both wifi locks and cpu wake lock with configured lease`() {
        val backend = FakeBackend()
        val records = mutableListOf<String>()
        val locks = TBoxStreamingLocks(
            logTag = "Mirroring",
            backend = backend,
            wakeLockRenewal = WakeLockRenewalPolicy(leaseDurationMillis = 4_000L, renewAfterMillis = 3_000L),
            clock = { 1_000L },
            logRecord = { records.add(it) },
            logWarning = { _, _ -> }
        )

        locks.acquire()

        assertEquals(1, backend.lowLatencyLocks.size)
        assertEquals("MOTO-HUB:Mirroring:low-latency", backend.lowLatencyLocks.single().tag)
        assertTrue(backend.lowLatencyLocks.single().isHeld)
        assertEquals(1, backend.highPerfLocks.size)
        assertEquals("MOTO-HUB:Mirroring:high-performance", backend.highPerfLocks.single().tag)
        assertTrue(backend.highPerfLocks.single().isHeld)
        assertEquals(1, backend.cpuLocks.size)
        assertEquals("Mirroring", backend.cpuLocks.single().tagSuffix)
        assertTrue(backend.cpuLocks.single().isHeld)
        assertEquals(listOf(4_000L), backend.cpuLocks.single().acquiredTimeouts)
        assertEquals(listOf("Mirroring Wi-Fi streaming locks acquired."), records)
    }

    @Test
    fun `renewWakeLockIfNeeded is a no-op before acquire, before threshold, and after release`() {
        val backend = FakeBackend()
        val records = mutableListOf<String>()
        val locks = TBoxStreamingLocks(
            logTag = "Android Auto",
            backend = backend,
            wakeLockRenewal = WakeLockRenewalPolicy(leaseDurationMillis = 4_000L, renewAfterMillis = 3_000L),
            clock = { 1_000L },
            logRecord = { records.add(it) },
            logWarning = { _, _ -> }
        )

        locks.renewWakeLockIfNeeded(10_000L)
        assertTrue(backend.cpuLocks.isEmpty())

        locks.acquire()
        locks.renewWakeLockIfNeeded(3_999L)
        assertEquals(listOf(4_000L), backend.cpuLocks.single().acquiredTimeouts)

        locks.renewWakeLockIfNeeded(4_000L)
        assertEquals(listOf(4_000L, 4_000L), backend.cpuLocks.single().acquiredTimeouts)
        assertTrue(records.any { it.contains("CPU wake lock renewed") })

        locks.release()
        locks.renewWakeLockIfNeeded(10_000L)
        assertEquals(listOf(4_000L, 4_000L), backend.cpuLocks.single().acquiredTimeouts)
    }

    @Test
    fun `renewWakeLockIfNeeded re-acquires early if OS dropped the wake lock`() {
        val backend = FakeBackend()
        val locks = TBoxStreamingLocks(
            logTag = "Mirroring",
            backend = backend,
            wakeLockRenewal = WakeLockRenewalPolicy(leaseDurationMillis = 4_000L, renewAfterMillis = 3_000L),
            clock = { 1_000L },
            logRecord = {},
            logWarning = { _, _ -> }
        )

        locks.acquire()
        backend.cpuLocks.single().isHeld = false

        locks.renewWakeLockIfNeeded(1_500L)
        assertTrue(backend.cpuLocks.single().isHeld)
        assertEquals(listOf(4_000L, 4_000L), backend.cpuLocks.single().acquiredTimeouts)
    }

    @Test
    fun `release releases every held lock even if one throws and is idempotent`() {
        val backend = FakeBackend(
            throwOnCpuRelease = true,
            throwOnLowLatencyRelease = true
        )
        val locks = TBoxStreamingLocks(
            logTag = "Mirroring",
            backend = backend,
            clock = { 1_000L },
            logRecord = {},
            logWarning = { _, _ -> }
        )

        locks.acquire()
        locks.release()
        locks.release()

        assertEquals(1, backend.cpuLocks.single().releaseCalls)
        assertEquals(1, backend.lowLatencyLocks.single().releaseCalls)
        assertEquals(1, backend.highPerfLocks.single().releaseCalls)
        assertFalse(backend.highPerfLocks.single().isHeld)
    }

    @Test
    fun `wifi lock failure still acquires cpu wake lock and release allows clean re-acquire`() {
        val backend = FakeBackend(throwOnLowLatencyCreate = true)
        val warnings = mutableListOf<String>()
        val locks = TBoxStreamingLocks(
            logTag = "Mirroring",
            backend = backend,
            clock = { 1_000L },
            logRecord = {},
            logWarning = { msg, _ -> warnings.add(msg) }
        )

        locks.acquire()
        assertEquals(1, warnings.size)
        assertEquals(1, backend.cpuLocks.size)
        assertTrue(backend.cpuLocks.single().isHeld)

        locks.release()
        assertFalse(backend.cpuLocks.single().isHeld)

        backend.throwOnLowLatencyCreate = false
        locks.acquire()
        assertEquals(1, backend.lowLatencyLocks.size)
        assertTrue(backend.lowLatencyLocks.single().isHeld)
        assertEquals(2, backend.cpuLocks.size)
        assertTrue(backend.cpuLocks.last().isHeld)
    }
}