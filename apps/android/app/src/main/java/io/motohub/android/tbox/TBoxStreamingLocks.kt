// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import io.motohub.android.session.ProjectionEventLog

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
 * Keeps the phone Wi-Fi path awake while a T-Box video stream is active, and optionally holds a
 * finite [PowerManager.PARTIAL_WAKE_LOCK] for modes that need CPU wake protection (Android Auto,
 * capped at 4 hours).
 *
 * Synchronized because `acquire()` runs on the main thread (`onStartCommand`) while `release()`
 * runs from `Dispatchers.IO` (`stopSession`) or `onDestroy()`.
 */
class TBoxStreamingLocks internal constructor(
    private val logTag: String,
    private val backend: StreamingLockBackend,
    private val holdCpuWakeLock: Boolean = false,
    private val cpuWakeLockTagSuffix: String = logTag,
    private val cpuWakeLockTimeoutMillis: Long = DEFAULT_CPU_WAKE_LOCK_TIMEOUT_MS,
    private val logRecord: (String) -> Unit = { ProjectionEventLog.record("NETWORK", it) },
    private val logWarning: (String, Throwable) -> Unit = { msg, err ->
        ProjectionEventLog.warning("NETWORK", msg, err)
    }
) {
    constructor(
        context: Context,
        logTag: String,
        holdCpuWakeLock: Boolean = false,
        cpuWakeLockTagSuffix: String = logTag
    ) : this(
        logTag = logTag,
        backend = AndroidStreamingLockBackend(context),
        holdCpuWakeLock = holdCpuWakeLock,
        cpuWakeLockTagSuffix = cpuWakeLockTagSuffix
    )

    private var lowLatencyLock: ManagedWifiLock? = null
    private var highPerformanceLock: ManagedWifiLock? = null
    private var cpuWakeLock: ManagedCpuWakeLock? = null

    @Synchronized
    fun acquire() {
        acquireWifiLocks()
        if (holdCpuWakeLock) {
            acquireCpuWakeLock()
        }
    }

    @Synchronized
    fun release() {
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

    private fun acquireCpuWakeLock() {
        try {
            val lock = cpuWakeLock
                ?: backend.createCpuWakeLock(cpuWakeLockTagSuffix)?.also { cpuWakeLock = it }
                ?: return
            if (!lock.isHeld) {
                lock.acquire(cpuWakeLockTimeoutMillis)
                logRecord("$logTag CPU wake lock acquired (${formatLease(cpuWakeLockTimeoutMillis)} ceiling).")
            }
        } catch (failure: Throwable) {
            logWarning(
                "$logTag CPU wake lock unavailable; continuing with Android defaults.",
                failure
            )
        }
    }

    private fun formatLease(millis: Long): String = when {
        millis >= 3_600_000L && millis % 3_600_000L == 0L -> "${millis / 3_600_000L}h"
        millis >= 60_000L && millis % 60_000L == 0L -> "${millis / 60_000L}m"
        else -> "${millis}ms"
    }

    companion object {
        const val DEFAULT_CPU_WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1_000L
    }
}
