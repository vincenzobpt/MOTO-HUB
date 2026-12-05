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

/**
 * Keeps the phone Wi-Fi path and CPU awake while a T-Box video stream is active.
 *
 * Synchronized because `acquire()` runs on the main thread (`onStartCommand`) while
 * `renewWakeLockIfNeeded()` and `release()` run from `Dispatchers.IO` (`stopSession` /
 * periodic watchdog ticks).
 */
class TBoxStreamingLocks(
    context: Context,
    private val logTag: String
) {
    // A Service may instantiate this helper before attachBaseContext(). Do not touch the context
    // until acquire(), which runs after the service is attached and in the foreground.
    private val componentContext = context
    private val wakeLockRenewal = WakeLockRenewalPolicy()
    private var active = false
    private var wifiManager: WifiManager? = null
    private var powerManager: PowerManager? = null
    private var lowLatencyLock: WifiManager.WifiLock? = null
    private var highPerformanceLock: WifiManager.WifiLock? = null
    private var cpuWakeLock: PowerManager.WakeLock? = null

    @Synchronized
    fun acquire() {
        active = true
        acquireWifiLocks()
        acquireCpuWakeLock(SystemClock.elapsedRealtime(), renewal = false)
    }

    /**
     * Extends the CPU partial wake lock before its 4-hour ceiling expires on long rides.
     * Safe to call on every watchdog / adaptive tick; performs no IPC until renewal is due.
     */
    @Synchronized
    fun renewWakeLockIfNeeded(nowElapsedMillis: Long = SystemClock.elapsedRealtime()) {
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
            val manager = wifiManager ?: componentContext.getSystemService(WifiManager::class.java)
                ?.also { wifiManager = it }
                ?: return
            @Suppress("DEPRECATION")
            if (lowLatencyLock == null) {
                lowLatencyLock = manager.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                    "MOTO-HUB:$logTag:low-latency"
                ).apply { setReferenceCounted(false) }
            }
            @Suppress("DEPRECATION")
            if (highPerformanceLock == null) {
                highPerformanceLock = manager.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "MOTO-HUB:$logTag:high-performance"
                ).apply { setReferenceCounted(false) }
            }
            var acquired = false
            if (lowLatencyLock?.isHeld != true) {
                lowLatencyLock?.acquire()
                acquired = true
            }
            if (highPerformanceLock?.isHeld != true) {
                highPerformanceLock?.acquire()
                acquired = true
            }
            if (acquired) {
                ProjectionEventLog.record("NETWORK", "$logTag Wi-Fi streaming locks acquired.")
            }
        } catch (failure: Throwable) {
            ProjectionEventLog.warning(
                "NETWORK",
                "$logTag Wi-Fi streaming locks unavailable; continuing with Android defaults.",
                failure
            )
        }
    }

    private fun acquireCpuWakeLock(nowElapsedMillis: Long, renewal: Boolean) {
        try {
            val manager = powerManager ?: componentContext.getSystemService(PowerManager::class.java)
                ?.also { powerManager = it }
                ?: return
            val lock = cpuWakeLock ?: manager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "${componentContext.packageName}:$logTag"
            ).apply {
                setReferenceCounted(false)
            }.also { cpuWakeLock = it }

            lock.acquire(wakeLockRenewal.leaseMillis)
            wakeLockRenewal.onAcquired(nowElapsedMillis)
            if (renewal) {
                ProjectionEventLog.record("NETWORK", "$logTag CPU wake lock renewed for long session.")
            }
        } catch (failure: Throwable) {
            ProjectionEventLog.warning(
                "NETWORK",
                "$logTag CPU wake lock unavailable; continuing with Android defaults.",
                failure
            )
        }
    }
}