// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight session handle used by [SessionRegistryState] JVM tests.
 *
 * Intentionally a regular class (not a data class) so each factory invocation produces a distinct
 * object identity (`!==`), matching how [TBoxSessionRegistry] compares handles by reference.
 */
internal class TestSessionHandle(
    val id: String,
    val link: TBoxLink
)

internal class TrackedSessionHandle(
    val handle: TestSessionHandle,
    private val disconnectedFlag: AtomicBoolean,
    private val disconnectCounter: AtomicInteger
) {
    val isDisconnected: Boolean get() = disconnectedFlag.get()
    val disconnectCount: Int get() = disconnectCounter.get()
}

/**
 * Factory for pure-JVM [SessionRegistryState] tests.
 *
 * Uses real [SessionRegistryState] and real [TBoxLink.WifiDirect] instances without touching
 * Android Context, ConnectivityManager, or global singleton state.
 */
internal object TBoxSessionTestFactory {
    private val nextHostOctet = AtomicInteger(2)

    fun createLink(
        hostOctet: Int = nextOctet(),
        onDisconnect: () -> Unit = {}
    ): TBoxLink.WifiDirect = TBoxLink.WifiDirect(
        bindIp = InetAddress.getByName("192.168.49.$hostOctet") as Inet4Address,
        gatewayIp = InetAddress.getByName("192.168.49.1") as Inet4Address,
        leaveGroup = onDisconnect
    )

    fun createHandle(
        id: String,
        hostOctet: Int = nextOctet()
    ): TrackedSessionHandle {
        val disconnected = AtomicBoolean(false)
        val count = AtomicInteger(0)
        val link = createLink(hostOctet = hostOctet) {
            disconnected.set(true)
            count.incrementAndGet()
        }
        return TrackedSessionHandle(
            handle = TestSessionHandle(id = id, link = link),
            disconnectedFlag = disconnected,
            disconnectCounter = count
        )
    }

    fun createRegistryState(): SessionRegistryState<TestSessionHandle> =
        SessionRegistryState()

    private fun nextOctet(): Int =
        nextHostOctet.getAndUpdate { current -> if (current >= 250) 2 else current + 1 }
}

/**
 * Real in-memory [FallbackStreakStore] for JVM unit and concurrency tests of
 * [AccessPointFallbackTracker].
 */
internal class InMemoryFallbackStreakStore(
    initial: Map<String, Int> = emptyMap()
) : FallbackStreakStore {
    private val values = ConcurrentHashMap(initial)
    private val writes = AtomicInteger(0)
    private val clears = AtomicInteger(0)

    val writeCount: Int get() = writes.get()
    val clearCount: Int get() = clears.get()

    override fun read(profileId: String): Int = values[profileId] ?: 0

    override fun write(profileId: String, streak: Int) {
        values[profileId] = streak
        writes.incrementAndGet()
    }

    override fun clear(profileId: String) {
        values.remove(profileId)
        clears.incrementAndGet()
    }

    fun currentStreak(profileId: String): Int = values[profileId] ?: 0
}

/** Factory for isolated [AccessPointFallbackTracker] test fixtures. */
internal object AccessPointFallbackTestFactory {
    fun createStore(initial: Map<String, Int> = emptyMap()): InMemoryFallbackStreakStore =
        InMemoryFallbackStreakStore(initial)

    fun createTracker(threshold: Int = 2): AccessPointFallbackTracker =
        AccessPointFallbackTracker(threshold = threshold)
}
