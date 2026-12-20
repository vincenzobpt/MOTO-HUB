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
    fun `mirroring acquires wifi locks only and does not hold a cpu wake lock by default`() {
        val backend = FakeBackend()
        val records = mutableListOf<String>()
        val locks = TBoxStreamingLocks(
            logTag = "Mirroring",
            backend = backend,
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
        assertTrue(backend.cpuLocks.isEmpty())
        assertEquals(listOf("Mirroring Wi-Fi streaming locks acquired."), records)
    }

    @Test
    fun `android auto acquires wifi locks and 4h capped cpu wake lock with preserved tag and acquisition log`() {
        val backend = FakeBackend()
        val records = mutableListOf<String>()
        val locks = TBoxStreamingLocks(
            logTag = "Android Auto",
            backend = backend,
            holdCpuWakeLock = true,
            cpuWakeLockTagSuffix = "AndroidAuto",
            logRecord = { records.add(it) },
            logWarning = { _, _ -> }
        )

        locks.acquire()

        assertEquals(1, backend.cpuLocks.size)
        assertEquals("AndroidAuto", backend.cpuLocks.single().tagSuffix)
        assertTrue(backend.cpuLocks.single().isHeld)
        assertEquals(
            listOf(TBoxStreamingLocks.DEFAULT_CPU_WAKE_LOCK_TIMEOUT_MS),
            backend.cpuLocks.single().acquiredTimeouts
        )
        assertEquals(
            listOf(
                "Android Auto Wi-Fi streaming locks acquired.",
                "Android Auto CPU wake lock acquired (4h ceiling)."
            ),
            records
        )
    }

    @Test
    fun `release releases every held lock even if one throws and is idempotent`() {
        val backend = FakeBackend(
            throwOnCpuRelease = true,
            throwOnLowLatencyRelease = true
        )
        val locks = TBoxStreamingLocks(
            logTag = "Android Auto",
            backend = backend,
            holdCpuWakeLock = true,
            cpuWakeLockTagSuffix = "AndroidAuto",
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
    fun `wifi lock failure still acquires cpu wake lock when enabled and release allows clean re-acquire`() {
        val backend = FakeBackend(throwOnLowLatencyCreate = true)
        val warnings = mutableListOf<String>()
        val locks = TBoxStreamingLocks(
            logTag = "Android Auto",
            backend = backend,
            holdCpuWakeLock = true,
            cpuWakeLockTagSuffix = "AndroidAuto",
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

    @Test
    fun `cpu wake lock failure warns once without disrupting wifi locks`() {
        val backend = FakeBackend(throwOnCpuCreate = true)
        val warnings = mutableListOf<String>()
        val locks = TBoxStreamingLocks(
            logTag = "Android Auto",
            backend = backend,
            holdCpuWakeLock = true,
            cpuWakeLockTagSuffix = "AndroidAuto",
            logRecord = {},
            logWarning = { msg, _ -> warnings.add(msg) }
        )

        locks.acquire()

        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("CPU wake lock unavailable"))
        assertTrue(backend.lowLatencyLocks.single().isHeld)
        assertTrue(backend.highPerfLocks.single().isHeld)
    }
}
