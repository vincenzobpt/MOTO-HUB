// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock
import io.motohub.android.session.ProjectionEventLog

/**
 * Tracks when a finite [PowerManager.PARTIAL_WAKE_LOCK] lease should be refreshed so long
 * motorcycle rides (4+ hours) never lose CPU wake protection mid-trip while still keeping a
 * bounded safety timeout if the process dies unexpectedly.
 */
internal class WakeLockRenewalPolicy(
    private val leaseDurationMillis: Long = DEFAULT_LEASE_MILLIS,
    private val renewAfterMillis: Long = DEFAULT_RENEW_AFTER_MILLIS
) {
    private var acquiredAtMillis: Long? = null

    val leaseMillis: Long get() = leaseDurationMillis

    fun onAcquired(nowElapsedMillis: Long) {
        acquiredAtMillis = nowElapsedMillis
    }

    fun onReleased() {
        acquiredAtMillis = null
    }

    fun shouldRenew(nowElapsedMillis: Long): Boolean {
        val last = acquiredAtMillis ?: return false
        return nowElapsedMillis - last >= renewAfterMillis
    }

    companion object {
        const val DEFAULT_LEASE_MILLIS = 4 * 60 * 60 * 1_000L
        const val DEFAULT_RENEW_AFTER_MILLIS = 3 * 60 * 60 * 1_000L
    }
}

internal interface ManagedWifiLock {
    val isHeld: Boolean
    fun acquire()
    fun release()
}

internal interface ManagedCpuWakeLock {
    val isHeld: Boolean
    fun acquire(timeoutMillis: Long)
    fun release()
}

internal interface StreamingLockBackend {
    fun createLowLatencyWifiLock(tag: String): ManagedWifiLock?
    fun createHighPerformanceWifiLock(tag: String): ManagedWifiLock?
    fun createCpuWakeLock(tagSuffix: String): ManagedCpuWakeLock?
}

private class AndroidStreamingLockBackend(
    // A Service may instantiate TBoxStreamingLocks before attachBaseContext(). Do not touch the
    // context until acquire(), which runs after the service is attached and in the foreground.
    private val componentContext: Context
) : StreamingLockBackend {
    private var wifiManager: WifiManager? = null
    private var powerManager: PowerManager? = null

    @Suppress("DEPRECATION")
    override fun createLowLatencyWifiLock(tag: String): ManagedWifiLock? {
        val manager = wifiManager ?: componentContext.getSystemService(WifiManager::class.java)
            ?.also { wifiManager = it }
            ?: return null
        val lock = manager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, tag)
            .apply { setReferenceCounted(false) }
        return WifiLockAdapter(lock)
    }

    @Suppress("DEPRECATION")
    override fun createHighPerformanceWifiLock(tag: String): ManagedWifiLock? {
        val manager = wifiManager ?: componentContext.getSystemService(WifiManager::class.java)
            ?.also { wifiManager = it }
            ?: return null
        val lock = manager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, tag)
            .apply { setReferenceCounted(false) }
        return WifiLockAdapter(lock)
    }

    override fun createCpuWakeLock(tagSuffix: String): ManagedCpuWakeLock? {
        val manager = powerManager ?: componentContext.getSystemService(PowerManager::class.java)
            ?.also { powerManager = it }
            ?: return null
        val lock = manager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "${componentContext.packageName}:$tagSuffix"
        ).apply { setReferenceCounted(false) }
        return CpuWakeLockAdapter(lock)
    }

    private class WifiLockAdapter(private val delegate: WifiManager.WifiLock) : ManagedWifiLock {
        override val isHeld: Boolean get() = delegate.isHeld
        override fun acquire() = delegate.acquire()
        override fun release() = delegate.release()
    }

    private class CpuWakeLockAdapter(private val delegate: PowerManager.WakeLock) : ManagedCpuWakeLock {
        override val isHeld: Boolean get() = delegate.isHeld
        override fun acquire(timeoutMillis: Long) = delegate.acquire(timeoutMillis)
        override fun release() = delegate.release()
    }
}

/**
 * Keeps the phone Wi-Fi path and CPU awake while a T-Box video stream is active.
 *
 * Synchronized because `acquire()` runs on the main thread (`onStartCommand`) while
 * `renewWakeLockIfNeeded()` and `release()` run from `Dispatchers.IO` (`stopSession` /
 * periodic watchdog ticks).
 */
class TBoxStreamingLocks internal constructor(
    private val logTag: String,
    private val backend: StreamingLockBackend,
    private val wakeLockRenewal: WakeLockRenewalPolicy = WakeLockRenewalPolicy(),
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val logRecord: (String) -> Unit = { ProjectionEventLog.record("NETWORK", it) },
    private val logWarning: (String, Throwable) -> Unit = { msg, err ->
        ProjectionEventLog.warning("NETWORK", msg, err)
    }
) {
    constructor(context: Context, logTag: String) : this(
        logTag = logTag,
        backend = AndroidStreamingLockBackend(context)
    )

    private var active = false
    private var lowLatencyLock: ManagedWifiLock? = null
    private var highPerformanceLock: ManagedWifiLock? = null
    private var cpuWakeLock: ManagedCpuWakeLock? = null

    @Synchronized
    fun acquire() {
        active = true
        acquireWifiLocks()
        acquireCpuWakeLock(clock(), renewal = false)
    }

    /**
     * Extends the CPU partial wake lock before its 4-hour ceiling expires on long rides.
     * Safe to call on every watchdog / adaptive tick; performs no IPC until renewal is due.
     */
    @Synchronized
    fun renewWakeLockIfNeeded(nowElapsedMillis: Long = clock()) {
        if (!active) return
        val lock = cpuWakeLock
        val needsRenew = lock == null || !lock.isHeld || wakeLockRenewal.shouldRenew(nowElapsedMillis)
        if (!needsRenew) return
        acquireCpuWakeLock(nowElapsedMillis, renewal = true)
    }

    @Synchronized
    fun release() {
        active = false
        wakeLockRenewal.onReleased()
        runCatching { if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release() }
        runCatching { if (lowLatencyLock?.isHeld == true) lowLatencyLock?.release() }
        runCatching { if (highPerformanceLock?.isHeld == true) highPerformanceLock?.release() }
        cpuWakeLock = null
        lowLatencyLock = null
        highPerformanceLock = null
    }

    private fun acquireWifiLocks() {
        try {
            if (lowLatencyLock == null) {
                lowLatencyLock = backend.createLowLatencyWifiLock("MOTO-HUB:$logTag:low-latency")
            }
            if (highPerformanceLock == null) {
                highPerformanceLock = backend.createHighPerformanceWifiLock("MOTO-HUB:$logTag:high-performance")
            }
            var acquired = false
            val low = lowLatencyLock
            if (low != null && !low.isHeld) {
                low.acquire()
                acquired = true
            }
            val high = highPerformanceLock
            if (high != null && !high.isHeld) {
                high.acquire()
                acquired = true
            }
            if (acquired) {
                logRecord("$logTag Wi-Fi streaming locks acquired.")
            }
        } catch (failure: Throwable) {
            logWarning(
                "$logTag Wi-Fi streaming locks unavailable; continuing with Android defaults.",
                failure
            )
        }
    }

    private fun acquireCpuWakeLock(nowElapsedMillis: Long, renewal: Boolean) {
        try {
            val lock = cpuWakeLock ?: backend.createCpuWakeLock(logTag)?.also { cpuWakeLock = it }
                ?: return
            lock.acquire(wakeLockRenewal.leaseMillis)
            wakeLockRenewal.onAcquired(nowElapsedMillis)
            if (renewal) {
                logRecord("$logTag CPU wake lock renewed for long session.")
            }
        } catch (failure: Throwable) {
            logWarning(
                "$logTag CPU wake lock unavailable; continuing with Android defaults.",
                failure
            )
        }
    }
}