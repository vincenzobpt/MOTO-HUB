// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import android.app.ActivityManager.RunningAppProcessInfo
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Test

class TBoxWifiDirectConnectorTest {
    @Test
    fun `matches the profile group name ignoring case and quotes`() {
        assertTrue(
            TBoxWifiDirectConnector.groupBelongsToProfile("DIRECT-CL-C450-1234", null, "DIRECT-CL-C450-1234")
        )
        assertTrue(
            TBoxWifiDirectConnector.groupBelongsToProfile("direct-cl-c450-1234", null, "\"DIRECT-CL-C450-1234\"")
        )
        assertTrue(
            TBoxWifiDirectConnector.groupBelongsToProfile(" DIRECT-AB12 ", null, "DIRECT-AB12")
        )
    }

    @Test
    fun `rejects a formed group that belongs to another device`() {
        assertFalse(
            TBoxWifiDirectConnector.groupBelongsToProfile("DIRECT-tv-LivingRoom", null, "DIRECT-CL-C450-1234")
        )
        assertFalse(
            TBoxWifiDirectConnector.groupBelongsToProfile("DIRECT-XY99-otherbike", null, "DIRECT-CL-C450-1234")
        )
    }

    @Test
    fun `accepts an unverifiable group name rather than breaking working joins`() {
        assertTrue(TBoxWifiDirectConnector.groupBelongsToProfile(null, null, "DIRECT-CL-C450-1234"))
        assertTrue(TBoxWifiDirectConnector.groupBelongsToProfile("", null, "DIRECT-CL-C450-1234"))
        assertTrue(TBoxWifiDirectConnector.groupBelongsToProfile("  ", null, "DIRECT-CL-C450-1234"))
    }

    /**
     * Field log 94b0a3da: the rider's dash raises a group called `DIRECT-iY` and his profile is
     * saved under the dash's P2P device name. Those two strings can never be equal, so the old
     * name-only check removed a link he had established by hand.
     */
    @Test
    fun `accepts the dash group when the profile holds its device name`() {
        assertTrue(
            TBoxWifiDirectConnector.groupBelongsToProfile("DIRECT-iY", "VOGE-5G-9fab", "VOGE-5G-9fab")
        )
        // Owner name unreadable: a mismatch here proves nothing, because it could not have matched.
        assertTrue(TBoxWifiDirectConnector.groupBelongsToProfile("DIRECT-iY", null, "VOGE-5G-9fab"))
        assertTrue(TBoxWifiDirectConnector.groupBelongsToProfile("DIRECT-iY", "  ", "VOGE-5G-9fab"))
        // Android's own naming, when the framework does put the peer inside the group name.
        assertTrue(
            TBoxWifiDirectConnector.groupBelongsToProfile("DIRECT-xy-VOGE-5G-9fab", null, "VOGE-5G-9fab")
        )
    }

    @Test
    fun `rejects a group whose owner is provably another device`() {
        // The only rejection a peer-name profile can make: the owner is readable and is someone else.
        assertFalse(
            TBoxWifiDirectConnector.groupBelongsToProfile("DIRECT-iY", "LivingRoom TV", "VOGE-5G-9fab")
        )
        assertFalse(
            TBoxWifiDirectConnector.groupBelongsToProfile("DIRECT-tv-LivingRoom", "LivingRoom", "VOGE-5G-9fab")
        )
    }

    @Test
    fun `the group owner identifies the dash for a group-name profile too`() {
        assertTrue(
            TBoxWifiDirectConnector.groupBelongsToProfile(
                "DIRECT-zz-renamed",
                "CFMOTO-EF7198",
                "DIRECT-go-CFMOTO-EF7198"
            )
        )
        // A DIRECT- profile keeps its strict rejection: the owner is readable and is not the dash.
        assertFalse(
            TBoxWifiDirectConnector.groupBelongsToProfile(
                "DIRECT-tv-LivingRoom",
                "LivingRoom",
                "DIRECT-go-CFMOTO-EF7198"
            )
        )
    }

    @Test
    fun `recovers the dash peer name from the group ssid`() {
        // The SSID riders actually reported from the field.
        assertEquals(
            "CFMOTO-EF7198",
            TBoxWifiDirectConnector.peerNameFromGroupSsid("DIRECT-go-CFMOTO-EF7198")
        )
        assertEquals(
            "CL-C450-1234",
            TBoxWifiDirectConnector.peerNameFromGroupSsid("\"DIRECT-XY-CL-C450-1234\" ")
        )
        assertEquals(
            "LivingRoom",
            TBoxWifiDirectConnector.peerNameFromGroupSsid("direct-tv-LivingRoom")
        )
    }

    @Test
    fun `falls back to a credential join when the ssid is not a DIRECT group name`() {
        assertNull(TBoxWifiDirectConnector.peerNameFromGroupSsid("MotoHubAP"))
        assertNull(TBoxWifiDirectConnector.peerNameFromGroupSsid("DIRECT-AB12"))
        assertNull(TBoxWifiDirectConnector.peerNameFromGroupSsid("DIRECT--"))
        assertNull(TBoxWifiDirectConnector.peerNameFromGroupSsid("DIRECT-go-"))
    }

    @Test
    fun `looks for the peer named inside a group ssid`() {
        assertEquals(
            "CFMOTO-EF7198",
            TBoxWifiDirectConnector.expectedPeerName("DIRECT-go-CFMOTO-EF7198")
        )
    }

    @Test
    fun `treats a non-group ssid as the peer name itself`() {
        // A rider's Voge: Android's own Wi-Fi Direct screen lists the dash as the device
        // "VOGE-5G-4474", and that same string is all the rider ever gets to enter. Deriving
        // nothing from it used to abandon discovery, which left no way in at all - the
        // credentials join cannot express a name without the DIRECT- prefix.
        assertEquals("VOGE-5G-4474", TBoxWifiDirectConnector.expectedPeerName("VOGE-5G-4474"))
        assertEquals("VOGE-5G-4474", TBoxWifiDirectConnector.expectedPeerName(" \"VOGE-5G-4474\" "))
        // A DIRECT- name that carries no device part is still all we have to search for.
        assertEquals("DIRECT-ee", TBoxWifiDirectConnector.expectedPeerName("DIRECT-ee"))
    }

    @Test
    fun `retries a refused join for as long as the budget can hold another round`() {
        // The shape the field log shows: a refused round comes back in about 2.5s, and the
        // whole-join budget is 35s. Four rounds is what that buys, and the rider gets one real
        // 30s attempt instead of a 2.5s one repeated by the watchdog.
        val budget = 35_000L
        assertTrue(TBoxWifiDirectConnector.shouldSettleAndRetryJoin(2_500L, budget))
        assertTrue(TBoxWifiDirectConnector.shouldSettleAndRetryJoin(11_000L, budget))
        assertTrue(TBoxWifiDirectConnector.shouldSettleAndRetryJoin(19_500L, budget))
        assertTrue(TBoxWifiDirectConnector.shouldSettleAndRetryJoin(26_000L, budget))
    }

    @Test
    fun `stops retrying while there is still time to report why`() {
        // The retry that would not fit is the one that matters: started anyway, it is cut off by
        // the 35s timeout and the rider is told the dash never formed a group - a statement about
        // the motorcycle, when the phone is the one refusing.
        val budget = 35_000L
        assertFalse(TBoxWifiDirectConnector.shouldSettleAndRetryJoin(26_001L, budget))
        assertFalse(TBoxWifiDirectConnector.shouldSettleAndRetryJoin(34_000L, budget))
        assertFalse(TBoxWifiDirectConnector.shouldSettleAndRetryJoin(60_000L, budget))
    }

    @Test
    fun `a budget too small for one settled round refuses the very first retry`() {
        assertFalse(
            TBoxWifiDirectConnector.shouldSettleAndRetryJoin(
                elapsedMillis = 0L,
                budgetMillis = 5_000L,
                settleMillis = 6_000L,
                roundCostMillis = 3_000L
            )
        )
    }

    @Test
    fun `a scan the phone refused is asked again, a silent dash is not`() {
        // SRT 900 SX on Android 16: with the app in the background discoverPeers() was refused in
        // 8 ms, and the join gave up at once saying the dash did not answer.
        assertTrue(TBoxWifiDirectConnector.retriesRefusedScan(scanRefused = true, hasPin = false))
        assertFalse(TBoxWifiDirectConnector.retriesRefusedScan(scanRefused = false, hasPin = false))
        assertFalse(TBoxWifiDirectConnector.retriesRefusedScan(scanRefused = true, hasPin = true))
    }

    @Test
    fun `a foreground service is not a window on screen`() {
        // The regression this whole change exists for. TBoxNetworkConnector's specifier gate
        // accepts IMPORTANCE_FOREGROUND_SERVICE, so reusing that threshold here would have
        // called support case f014ce61's refusals "foreground" and changed nothing.
        assertFalse(
            TBoxWifiDirectConnector.hasNoVisibleWindow(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        )
        assertTrue(
            TBoxWifiDirectConnector.hasNoVisibleWindow(
                RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
            )
        )
        assertTrue(
            TBoxWifiDirectConnector.hasNoVisibleWindow(RunningAppProcessInfo.IMPORTANCE_VISIBLE)
        )
        assertTrue(
            TBoxWifiDirectConnector.hasNoVisibleWindow(RunningAppProcessInfo.IMPORTANCE_CACHED)
        )
    }

    @Test
    fun `a join that never had a window tells the rider to open the app`() {
        val advice = TBoxWifiDirectConnector.joinRefusalAdvice(
            ssid = "DIRECT-VOGE-057543",
            appName = "MOTO-HUB",
            peerSeen = false,
            peerListClearedOnStop = false,
            everHadAWindow = false
        )
        assertTrue(advice.contains("Open MOTO-HUB"))
        // The advice that cannot apply must be absent, not merely outranked: a rider who reads
        // "turn Wi-Fi off and on" does it, and then investigates the wrong thing.
        assertFalse(advice.contains("Turn Wi-Fi off"))
    }

    @Test
    fun `a stack that scanned and found the dash keeps its own advice`() {
        // peerSeen means the framework worked, whatever the window was doing, so the window
        // branch must not steal a case it cannot explain.
        val advice = TBoxWifiDirectConnector.joinRefusalAdvice(
            ssid = "DIRECT-VOGE-057543",
            appName = "MOTO-HUB",
            peerSeen = true,
            peerListClearedOnStop = false,
            everHadAWindow = false
        )
        assertTrue(advice.contains("connection page"))
        assertFalse(advice.contains("Open MOTO-HUB"))

        val cleared = TBoxWifiDirectConnector.joinRefusalAdvice(
            ssid = "DIRECT-VOGE-057543",
            appName = "MOTO-HUB",
            peerSeen = true,
            peerListClearedOnStop = true,
            everHadAWindow = false
        )
        assertTrue(cleared.contains("peer list"))
    }

    @Test
    fun `a join refused with the app on screen still blames the stack`() {
        val advice = TBoxWifiDirectConnector.joinRefusalAdvice(
            ssid = "DIRECT-VOGE-057543",
            appName = "MOTO-HUB",
            peerSeen = false,
            peerListClearedOnStop = false,
            everHadAWindow = true
        )
        assertTrue(advice.contains("Turn Wi-Fi off"))
    }

    @Test
    fun `the importance reading is named, not left as a number`() {
        assertEquals(
            "foreground service only",
            TBoxWifiDirectConnector.importanceName(
                RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
            )
        )
        assertEquals(
            "on screen",
            TBoxWifiDirectConnector.importanceName(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        )
        assertEquals("importance 7", TBoxWifiDirectConnector.importanceName(7))
    }

    private fun ipv4(literal: String): Inet4Address = InetAddress.getByName(literal) as Inet4Address

    /**
     * GitHub issue #12, Zontes 350E: the dash is the Group Owner and puts its group on
     * 192.168.2.0/24, not the 192.168.49.0/24 Android uses for a group IT forms. The phone's
     * 192.168.2.20 used to be walked straight past, and the join died reporting that no
     * "192.168.49.x" address had appeared.
     */
    @Test
    fun `the phone address is accepted on whatever subnet the dash's group owner chose`() {
        assertTrue(
            TBoxWifiDirectConnector.sharesSubnet(ipv4("192.168.2.20"), 24, ipv4("192.168.2.1"))
        )
        assertTrue(
            TBoxWifiDirectConnector.sharesSubnet(ipv4("192.168.49.37"), 24, ipv4("192.168.49.1"))
        )
    }

    @Test
    fun `an address on another subnet is not mistaken for the p2p one`() {
        // The rider's home Wi-Fi in the same issue: wlan0 holds 192.168.43.197 throughout.
        assertFalse(
            TBoxWifiDirectConnector.sharesSubnet(ipv4("192.168.43.197"), 24, ipv4("192.168.2.1"))
        )
        assertFalse(
            TBoxWifiDirectConnector.sharesSubnet(ipv4("192.168.49.37"), 24, ipv4("192.168.2.1"))
        )
    }

    @Test
    fun `the prefix length is honoured, not assumed to be 24`() {
        assertTrue(
            TBoxWifiDirectConnector.sharesSubnet(ipv4("192.168.3.20"), 16, ipv4("192.168.2.1"))
        )
        assertFalse(
            TBoxWifiDirectConnector.sharesSubnet(ipv4("192.168.3.20"), 24, ipv4("192.168.2.1"))
        )
        assertTrue(
            TBoxWifiDirectConnector.sharesSubnet(ipv4("10.1.2.3"), 32, ipv4("10.1.2.3"))
        )
    }

    /** -1 is what the platform reports for an address it could not describe. Never a match. */
    @Test
    fun `an unreadable prefix length matches nothing`() {
        assertFalse(
            TBoxWifiDirectConnector.sharesSubnet(ipv4("192.168.2.20"), -1, ipv4("192.168.2.1"))
        )
        assertFalse(
            TBoxWifiDirectConnector.sharesSubnet(ipv4("192.168.2.20"), 0, ipv4("192.168.2.1"))
        )
        assertFalse(
            TBoxWifiDirectConnector.sharesSubnet(ipv4("192.168.2.20"), 33, ipv4("192.168.2.1"))
        )
    }

    @Test
    fun `stops discovery unless PIN join or known evicting phone with a discovered peer`() {
        assertTrue(
            TBoxWifiDirectConnector.shouldStopDiscoveryBeforeConnect(
                wpsPin = null,
                knownPeerListClearedOnStop = false,
                hasPeer = true
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldStopDiscoveryBeforeConnect(
                wpsPin = "12345678",
                knownPeerListClearedOnStop = false,
                hasPeer = true
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldStopDiscoveryBeforeConnect(
                wpsPin = "12345678",
                knownPeerListClearedOnStop = false,
                hasPeer = false
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldStopDiscoveryBeforeConnect(
                wpsPin = null,
                knownPeerListClearedOnStop = true,
                hasPeer = true
            )
        )
        // Dash not found (hasPeer == false): always stop discovery before credentials connect().
        assertTrue(
            TBoxWifiDirectConnector.shouldStopDiscoveryBeforeConnect(
                wpsPin = null,
                knownPeerListClearedOnStop = true,
                hasPeer = false
            )
        )
    }

    @Test
    fun `wasPeerClearedOnStop ignores requestPeers timeouts or failures and detects confirmed eviction`() {
        assertFalse(
            TBoxWifiDirectConnector.wasPeerClearedOnStop(
                peerAddress = "aa:bb:cc:dd:ee:ff",
                peersAfterStop = null
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.wasPeerClearedOnStop(
                peerAddress = "aa:bb:cc:dd:ee:ff",
                peersAfterStop = listOf("AA:BB:CC:DD:EE:FF")
            )
        )
        assertTrue(
            TBoxWifiDirectConnector.wasPeerClearedOnStop(
                peerAddress = "aa:bb:cc:dd:ee:ff",
                peersAfterStop = emptyList()
            )
        )
        assertTrue(
            TBoxWifiDirectConnector.wasPeerClearedOnStop(
                peerAddress = "aa:bb:cc:dd:ee:ff",
                peersAfterStop = listOf("11:22:33:44:55:66")
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.wasPeerClearedOnStop(
                peerAddress = null,
                peersAfterStop = emptyList()
            )
        )
    }

    @Test
    fun `skips the doomed first address attempt only in the round where stopPeerDiscovery evicted the peer`() {
        assertTrue(
            TBoxWifiDirectConnector.shouldSkipFirstAddressAttempt(
                peerClearedThisRound = true,
                hasPeer = true
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldSkipFirstAddressAttempt(
                peerClearedThisRound = false,
                hasPeer = true
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldSkipFirstAddressAttempt(
                peerClearedThisRound = true,
                hasPeer = false
            )
        )
    }

    @Test
    fun `handles kept-discovery connect failure on attempt 0 rejection, excluding BUSY and peerless connects`() {
        assertTrue(
            TBoxWifiDirectConnector.shouldHandleKeptDiscoveryConnectFailure(
                keptDiscoveryForQuirk = true,
                attempt = 0,
                hasAddressPeer = true,
                connectReason = android.net.wifi.p2p.WifiP2pManager.ERROR
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldHandleKeptDiscoveryConnectFailure(
                keptDiscoveryForQuirk = true,
                attempt = 0,
                hasAddressPeer = true,
                connectReason = android.net.wifi.p2p.WifiP2pManager.BUSY
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldHandleKeptDiscoveryConnectFailure(
                keptDiscoveryForQuirk = true,
                attempt = 0,
                hasAddressPeer = true,
                connectReason = null
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldHandleKeptDiscoveryConnectFailure(
                keptDiscoveryForQuirk = true,
                attempt = 0,
                hasAddressPeer = false,
                connectReason = android.net.wifi.p2p.WifiP2pManager.ERROR
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldHandleKeptDiscoveryConnectFailure(
                keptDiscoveryForQuirk = false,
                attempt = 0,
                hasAddressPeer = true,
                connectReason = android.net.wifi.p2p.WifiP2pManager.ERROR
            )
        )
        // Android 16 background refusal without a visible window must never disable the quirk.
        assertFalse(
            TBoxWifiDirectConnector.shouldHandleKeptDiscoveryConnectFailure(
                keptDiscoveryForQuirk = true,
                attempt = 0,
                hasAddressPeer = true,
                connectReason = android.net.wifi.p2p.WifiP2pManager.ERROR,
                hasVisibleWindow = false
            )
        )
    }

    @Test
    fun `post-join discovery stop runs only for kept-discovery quirk joins, never PIN joins`() {
        assertTrue(
            TBoxWifiDirectConnector.shouldStopDiscoveryAfterJoin(
                keptDiscoveryForQuirk = true,
                discoveryLeftRunning = true
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldStopDiscoveryAfterJoin(
                keptDiscoveryForQuirk = false,
                discoveryLeftRunning = true
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldStopDiscoveryAfterJoin(
                keptDiscoveryForQuirk = true,
                discoveryLeftRunning = false
            )
        )
    }

    private class InMemoryQuirkStore(
        private val buildFingerprint: String = "test-build-1"
    ) : TBoxWifiDirectConnector.P2pQuirkStore {
        private var clearedBuild: String? = null
        private var failedBuild: String? = null
        private var failureCount: Int = 0
        private var failureBuild: String? = null

        override fun isPeerListClearedOnStopRemembered(): Boolean =
            failedBuild != buildFingerprint && clearedBuild == buildFingerprint

        override fun rememberPeerListClearedOnStop() {
            if (failedBuild == buildFingerprint) return
            clearedBuild = buildFingerprint
        }

        override fun recordKeptDiscoveryFailure(): Boolean {
            if (failedBuild == buildFingerprint) return true
            val current = if (failureBuild == buildFingerprint) failureCount else 0
            val next = current + 1
            if (next >= TBoxWifiDirectConnector.KEPT_DISCOVERY_FAILURE_THRESHOLD) {
                clearedBuild = null
                failureCount = 0
                failureBuild = null
                failedBuild = buildFingerprint
                return true
            }
            failureBuild = buildFingerprint
            failureCount = next
            return false
        }

        override fun resetKeptDiscoveryFailures() {
            failureCount = 0
            failureBuild = null
        }
    }

    private data class RecordedConnectCall(
        val mode: TBoxWifiDirectConnector.P2pConnectMode,
        val address: String?,
        val discoveryRunningAtCall: Boolean
    )

    private class FakeP2pRoundAdapter(
        private val footprint: TBoxWifiDirectConnector.P2pJoinFootprint,
        private val peerToDiscover: TBoxWifiDirectConnector.P2pDiscoveredPeer?,
        private val peersAfterStop: Collection<String>?,
        private val credentialsSupported: Boolean = true,
        private val refuseScan: Boolean = false,
        private val visibleWindow: Boolean = true,
        private val onConnect: (TBoxWifiDirectConnector.P2pConnectMode, String?, Boolean) -> Int? =
            { _, _, _ -> null }
    ) : TBoxWifiDirectConnector.P2pRoundAdapter {
        val connectCalls = mutableListOf<RecordedConnectCall>()
        var stopDiscoveryCount = 0
        var delayCount = 0
        var outcomeError: String? = null
        var discoveryCurrentlyRunning = false

        override suspend fun discoverPeer(): TBoxWifiDirectConnector.P2pDiscoveredPeer? {
            if (refuseScan) {
                footprint.discoveryRefused = true
                footprint.lastScanRefused = true
                return null
            }
            footprint.lastScanRefused = false
            footprint.discoveryStarted = true
            footprint.discoveryLeftRunning = true
            discoveryCurrentlyRunning = true
            if (peerToDiscover != null) footprint.peerSeen = true
            return peerToDiscover
        }

        override suspend fun stopPeerDiscovery() {
            stopDiscoveryCount++
            discoveryCurrentlyRunning = false
        }

        override suspend fun requestPeerAddressesAfterStop(): Collection<String>? = peersAfterStop

        override suspend fun cancelPendingInvitation() = Unit

        override fun hasCredentialsConfig(): Boolean = credentialsSupported

        override suspend fun issueConnect(
            mode: TBoxWifiDirectConnector.P2pConnectMode,
            address: String?
        ): Int? {
            connectCalls += RecordedConnectCall(mode, address, discoveryCurrentlyRunning)
            return onConnect(mode, address, discoveryCurrentlyRunning)
        }

        override suspend fun logRejectionDiagnostics(address: String?) = Unit

        override fun onOutcomeFailed(message: String) {
            outcomeError = message
        }

        override fun isOutcomeCompleted(): Boolean = outcomeError != null

        override fun hasVisibleWindow(): Boolean = visibleWindow

        override suspend fun delayBeforeRetry() {
            delayCount++
        }

        override fun log(message: String) = Unit
    }

    @Test
    fun `flow on standard phone stops discovery, connects by address, and does not remember quirk`() =
        kotlinx.coroutines.runBlocking {
            val store = InMemoryQuirkStore()
            val footprint = TBoxWifiDirectConnector.P2pJoinFootprint()
            val peer = TBoxWifiDirectConnector.P2pDiscoveredPeer("aa:bb:cc:dd:ee:01")
            val adapter = FakeP2pRoundAdapter(
                footprint = footprint,
                peerToDiscover = peer,
                peersAfterStop = listOf(peer.address)
            )

            val reason = TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = footprint,
                quirkStore = store,
                adapter = adapter
            )

            assertNull(reason)
            assertEquals(1, adapter.stopDiscoveryCount)
            assertEquals(1, adapter.connectCalls.size)
            assertEquals(
                TBoxWifiDirectConnector.P2pConnectMode.ADDRESS,
                adapter.connectCalls[0].mode
            )
            assertFalse(adapter.connectCalls[0].discoveryRunningAtCall)
            assertFalse(store.isPeerListClearedOnStopRemembered())

            var postJoinStops = 0
            TBoxWifiDirectConnector.onJoinSucceeded(footprint) { postJoinStops++ }
            assertEquals(0, postJoinStops)
        }

    @Test
    fun `flow on evicting phone skips doomed attempt 0 on join 1 then keeps discovery on join 2 and stops fire-and-forget`() =
        kotlinx.coroutines.runBlocking {
            val store = InMemoryQuirkStore()
            val peer = TBoxWifiDirectConnector.P2pDiscoveredPeer("aa:bb:cc:dd:ee:02")

            // Join 1: standard path sees peer evicted, skips attempt 0, connects via credentials, stores quirk.
            val fp1 = TBoxWifiDirectConnector.P2pJoinFootprint()
            val adapter1 = FakeP2pRoundAdapter(
                footprint = fp1,
                peerToDiscover = peer,
                peersAfterStop = emptyList()
            )
            val reason1 = TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = fp1,
                quirkStore = store,
                adapter = adapter1
            )
            assertNull(reason1)
            assertEquals(1, adapter1.stopDiscoveryCount)
            assertEquals(1, adapter1.connectCalls.size)
            assertEquals(
                TBoxWifiDirectConnector.P2pConnectMode.CREDENTIALS,
                adapter1.connectCalls[0].mode
            )
            assertFalse(adapter1.connectCalls[0].discoveryRunningAtCall)
            assertTrue(store.isPeerListClearedOnStopRemembered())

            // Join 2: remembered quirk keeps discovery running for address connect, then stops after hand-off.
            val fp2 = TBoxWifiDirectConnector.P2pJoinFootprint()
            val adapter2 = FakeP2pRoundAdapter(
                footprint = fp2,
                peerToDiscover = peer,
                peersAfterStop = emptyList()
            )
            val reason2 = TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = fp2,
                quirkStore = store,
                adapter = adapter2
            )
            assertNull(reason2)
            assertEquals(0, adapter2.stopDiscoveryCount)
            assertEquals(1, adapter2.connectCalls.size)
            assertEquals(
                TBoxWifiDirectConnector.P2pConnectMode.ADDRESS,
                adapter2.connectCalls[0].mode
            )
            assertTrue(adapter2.connectCalls[0].discoveryRunningAtCall)
            assertTrue(fp2.keptDiscoveryForQuirk)

            var postJoinStops = 0
            TBoxWifiDirectConnector.onJoinSucceeded(fp2) { postJoinStops++ }
            assertEquals(1, postJoinStops)
            assertFalse(fp2.discoveryLeftRunning)
        }

    @Test
    fun `flow requires two consecutive visible timeouts to disable kept-discovery and resets count on success`() =
        kotlinx.coroutines.runBlocking {
            val store = InMemoryQuirkStore()
            val peer = TBoxWifiDirectConnector.P2pDiscoveredPeer("aa:bb:cc:dd:ee:03")

            // Join 1: eviction detected -> remembers quirk and succeeds via credentials.
            val fp1 = TBoxWifiDirectConnector.P2pJoinFootprint().apply { everHadAWindow = true }
            TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = fp1,
                quirkStore = store,
                adapter = FakeP2pRoundAdapter(fp1, peer, emptyList())
            )
            assertTrue(store.isPeerListClearedOnStopRemembered())

            // Single timeout (e.g. dash switched off after discovery) does NOT disable the quirk.
            val fp2 = TBoxWifiDirectConnector.P2pJoinFootprint().apply { everHadAWindow = true }
            TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = fp2,
                quirkStore = store,
                adapter = FakeP2pRoundAdapter(fp2, peer, emptyList())
            )
            assertTrue(fp2.keptDiscoveryForQuirk)
            TBoxWifiDirectConnector.onJoinTimedOut(fp2, store, hasVisibleWindow = true) {}
            assertTrue(store.isPeerListClearedOnStopRemembered())

            // Rider locked the phone after join started (everHadAWindow=true, but no visible window
            // at the moment of timeout): does NOT count as a second strike.
            val fpLocked = TBoxWifiDirectConnector.P2pJoinFootprint().apply { everHadAWindow = true }
            TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = fpLocked,
                quirkStore = store,
                adapter = FakeP2pRoundAdapter(fpLocked, peer, emptyList())
            )
            assertTrue(fpLocked.keptDiscoveryForQuirk)
            TBoxWifiDirectConnector.onJoinTimedOut(fpLocked, store, hasVisibleWindow = false) {}
            assertTrue(store.isPeerListClearedOnStopRemembered())

            // A successful kept-discovery join resets the consecutive failure count back to zero.
            val fpSuccess = TBoxWifiDirectConnector.P2pJoinFootprint().apply { everHadAWindow = true }
            TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = fpSuccess,
                quirkStore = store,
                adapter = FakeP2pRoundAdapter(fpSuccess, peer, emptyList())
            )
            TBoxWifiDirectConnector.onJoinSucceeded(fpSuccess, store) {}
            assertTrue(store.isPeerListClearedOnStopRemembered())

            // Two consecutive visible timeouts disable kept-discovery for the OS build.
            repeat(2) { idx ->
                val fpTimeout = TBoxWifiDirectConnector.P2pJoinFootprint().apply { everHadAWindow = true }
                TBoxWifiDirectConnector.runAttemptJoin(
                    ssid = "DIRECT-go-CFMOTO-1234",
                    wpsPin = null,
                    footprint = fpTimeout,
                    quirkStore = store,
                    adapter = FakeP2pRoundAdapter(fpTimeout, peer, emptyList())
                )
                assertTrue(fpTimeout.keptDiscoveryForQuirk)
                TBoxWifiDirectConnector.onJoinTimedOut(fpTimeout, store, hasVisibleWindow = true) {}
                if (idx == 0) {
                    assertTrue(store.isPeerListClearedOnStopRemembered())
                } else {
                    assertFalse(store.isPeerListClearedOnStopRemembered())
                }
            }

            // Subsequent joins stay on the standard credentials path and never flip back.
            repeat(2) {
                val fp = TBoxWifiDirectConnector.P2pJoinFootprint().apply { everHadAWindow = true }
                val adapter = FakeP2pRoundAdapter(fp, peer, emptyList())
                val reason = TBoxWifiDirectConnector.runAttemptJoin(
                    ssid = "DIRECT-go-CFMOTO-1234",
                    wpsPin = null,
                    footprint = fp,
                    quirkStore = store,
                    adapter = adapter
                )
                assertNull(reason)
                assertEquals(1, adapter.stopDiscoveryCount)
                assertFalse(fp.keptDiscoveryForQuirk)
                assertEquals(1, adapter.connectCalls.size)
                assertEquals(
                    TBoxWifiDirectConnector.P2pConnectMode.CREDENTIALS,
                    adapter.connectCalls[0].mode
                )
                assertFalse(adapter.connectCalls[0].discoveryRunningAtCall)
                assertFalse(store.isPeerListClearedOnStopRemembered())
            }
        }

    @Test
    fun `flow does not disable kept-discovery on attempt 0 rejection or timeout without a visible window`() =
        kotlinx.coroutines.runBlocking {
            val store = InMemoryQuirkStore().apply { rememberPeerListClearedOnStop() }
            val peer = TBoxWifiDirectConnector.P2pDiscoveredPeer("aa:bb:cc:dd:ee:07")
            val footprint = TBoxWifiDirectConnector.P2pJoinFootprint().apply { everHadAWindow = false }
            val adapter = FakeP2pRoundAdapter(
                footprint = footprint,
                peerToDiscover = peer,
                peersAfterStop = emptyList(),
                visibleWindow = false,
                onConnect = { _, _, _ -> android.net.wifi.p2p.WifiP2pManager.ERROR }
            )

            val reason = TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = footprint,
                quirkStore = store,
                adapter = adapter
            )

            assertEquals(android.net.wifi.p2p.WifiP2pManager.ERROR, reason)
            assertTrue(store.isPeerListClearedOnStopRemembered())

            // Even if the background join later hits the 35s timeout without ever showing a window,
            // the quirk remains intact.
            repeat(2) {
                TBoxWifiDirectConnector.onJoinTimedOut(footprint, store, hasVisibleWindow = false) {}
            }
            assertTrue(store.isPeerListClearedOnStopRemembered())
        }

    @Test
    fun `flow stops discovery before credentials connect when quirk is remembered but dash was not found`() =
        kotlinx.coroutines.runBlocking {
            val store = InMemoryQuirkStore().apply { rememberPeerListClearedOnStop() }
            val footprint = TBoxWifiDirectConnector.P2pJoinFootprint()
            val adapter = FakeP2pRoundAdapter(
                footprint = footprint,
                peerToDiscover = null,
                peersAfterStop = emptyList()
            )

            val reason = TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = footprint,
                quirkStore = store,
                adapter = adapter
            )

            assertNull(reason)
            assertEquals(1, adapter.stopDiscoveryCount)
            assertFalse(footprint.keptDiscoveryForQuirk)
            assertEquals(1, adapter.connectCalls.size)
            assertEquals(
                TBoxWifiDirectConnector.P2pConnectMode.CREDENTIALS,
                adapter.connectCalls[0].mode
            )
            assertFalse(adapter.connectCalls[0].discoveryRunningAtCall)
        }

    @Test
    fun `flow stops discovery before credentials attempt 1 on attempt 0 refusal and disables quirk only after two strikes`() =
        kotlinx.coroutines.runBlocking {
            val store = InMemoryQuirkStore().apply { rememberPeerListClearedOnStop() }
            val peer = TBoxWifiDirectConnector.P2pDiscoveredPeer("aa:bb:cc:dd:ee:04")

            // Strike 1: attempt 0 fails with scan running (e.g. wedged HyperOS stack); attempt 1
            // stops discovery first and succeeds inside the same round, while keeping the quirk on.
            val fp1 = TBoxWifiDirectConnector.P2pJoinFootprint()
            val adapter1 = FakeP2pRoundAdapter(
                footprint = fp1,
                peerToDiscover = peer,
                peersAfterStop = emptyList(),
                onConnect = { _, _, discoveryRunning ->
                    if (discoveryRunning) android.net.wifi.p2p.WifiP2pManager.ERROR else null
                }
            )
            val reason1 = TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = fp1,
                quirkStore = store,
                adapter = adapter1
            )
            assertNull(reason1)
            assertEquals(2, adapter1.connectCalls.size)
            assertEquals(TBoxWifiDirectConnector.P2pConnectMode.ADDRESS, adapter1.connectCalls[0].mode)
            assertTrue(adapter1.connectCalls[0].discoveryRunningAtCall)
            assertEquals(TBoxWifiDirectConnector.P2pConnectMode.CREDENTIALS, adapter1.connectCalls[1].mode)
            assertFalse(adapter1.connectCalls[1].discoveryRunningAtCall)
            assertEquals(1, adapter1.stopDiscoveryCount)
            assertFalse(fp1.keptDiscoveryForQuirk)
            assertTrue(store.isPeerListClearedOnStopRemembered())

            // Strike 2: second consecutive attempt-0 refusal disables kept-discovery for the build.
            val fp2 = TBoxWifiDirectConnector.P2pJoinFootprint()
            val adapter2 = FakeP2pRoundAdapter(
                footprint = fp2,
                peerToDiscover = peer,
                peersAfterStop = emptyList(),
                onConnect = { _, _, discoveryRunning ->
                    if (discoveryRunning) android.net.wifi.p2p.WifiP2pManager.ERROR else null
                }
            )
            val reason2 = TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = fp2,
                quirkStore = store,
                adapter = adapter2
            )
            assertNull(reason2)
            assertEquals(2, adapter2.connectCalls.size)
            assertFalse(adapter2.connectCalls[1].discoveryRunningAtCall)
            assertEquals(1, adapter2.stopDiscoveryCount)
            assertFalse(fp2.keptDiscoveryForQuirk)
            assertFalse(store.isPeerListClearedOnStopRemembered())

            // Subsequent eviction does not re-enable kept-discovery on this build.
            store.rememberPeerListClearedOnStop()
            assertFalse(store.isPeerListClearedOnStopRemembered())
        }

    @Test
    fun `flow counts one kept-discovery strike per join across refused rounds and the timeout`() =
        kotlinx.coroutines.runBlocking {
            val store = InMemoryQuirkStore().apply { rememberPeerListClearedOnStop() }
            val peer = TBoxWifiDirectConnector.P2pDiscoveredPeer("aa:bb:cc:dd:ee:07")
            // A wedged stack: every connect() is refused, with or without the scan running.
            val refuseAll: (TBoxWifiDirectConnector.P2pConnectMode, String?, Boolean) -> Int? =
                { _, _, _ -> android.net.wifi.p2p.WifiP2pManager.ERROR }

            // Join 1: join() runs three rounds on the same footprint, all refused.
            val fp1 = TBoxWifiDirectConnector.P2pJoinFootprint()
            repeat(3) {
                val reason = TBoxWifiDirectConnector.runAttemptJoin(
                    ssid = "DIRECT-go-CFMOTO-1234",
                    wpsPin = null,
                    footprint = fp1,
                    quirkStore = store,
                    adapter = FakeP2pRoundAdapter(fp1, peer, emptyList(), onConnect = refuseAll)
                )
                assertEquals(android.net.wifi.p2p.WifiP2pManager.ERROR, reason)
            }
            assertTrue(fp1.keptDiscoveryStrikeCounted)
            assertTrue(store.isPeerListClearedOnStopRemembered())

            // A last round is accepted with the scan running and the join then times out: still
            // the same join, still one strike.
            val reason = TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = fp1,
                quirkStore = store,
                adapter = FakeP2pRoundAdapter(fp1, peer, emptyList())
            )
            assertNull(reason)
            assertTrue(fp1.keptDiscoveryForQuirk)
            TBoxWifiDirectConnector.onJoinTimedOut(fp1, store, hasVisibleWindow = true) {}
            assertTrue(store.isPeerListClearedOnStopRemembered())

            // Join 2 fails the same way: that is the second strike, and it disables the quirk.
            val fp2 = TBoxWifiDirectConnector.P2pJoinFootprint()
            TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = fp2,
                quirkStore = store,
                adapter = FakeP2pRoundAdapter(fp2, peer, emptyList(), onConnect = refuseAll)
            )
            assertFalse(store.isPeerListClearedOnStopRemembered())
        }

    @Test
    fun `flow leaves discovery running on PIN joins and skips post-join stopPeerDiscovery`() =
        kotlinx.coroutines.runBlocking {
            val store = InMemoryQuirkStore()
            val footprint = TBoxWifiDirectConnector.P2pJoinFootprint()
            val peer = TBoxWifiDirectConnector.P2pDiscoveredPeer("aa:bb:cc:dd:ee:05")
            val adapter = FakeP2pRoundAdapter(
                footprint = footprint,
                peerToDiscover = peer,
                peersAfterStop = emptyList()
            )

            val reason = TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "mySPIN-dash",
                wpsPin = "12345678",
                footprint = footprint,
                quirkStore = store,
                adapter = adapter
            )

            assertNull(reason)
            assertEquals(0, adapter.stopDiscoveryCount)
            assertFalse(footprint.keptDiscoveryForQuirk)
            assertTrue(footprint.discoveryLeftRunning)
            assertEquals(1, adapter.connectCalls.size)
            assertTrue(adapter.connectCalls[0].discoveryRunningAtCall)

            var postJoinStops = 0
            TBoxWifiDirectConnector.onJoinSucceeded(footprint) { postJoinStops++ }
            assertEquals(0, postJoinStops)
            assertTrue(footprint.discoveryLeftRunning)
        }

    @Test
    fun `flow ignores null requestPeers readback after stop without skipping attempt 0 or storing quirk`() =
        kotlinx.coroutines.runBlocking {
            val store = InMemoryQuirkStore()
            val footprint = TBoxWifiDirectConnector.P2pJoinFootprint()
            val peer = TBoxWifiDirectConnector.P2pDiscoveredPeer("aa:bb:cc:dd:ee:06")
            val adapter = FakeP2pRoundAdapter(
                footprint = footprint,
                peerToDiscover = peer,
                peersAfterStop = null
            )

            val reason = TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "DIRECT-go-CFMOTO-1234",
                wpsPin = null,
                footprint = footprint,
                quirkStore = store,
                adapter = adapter
            )

            assertNull(reason)
            assertEquals(1, adapter.stopDiscoveryCount)
            assertEquals(1, adapter.connectCalls.size)
            assertEquals(
                TBoxWifiDirectConnector.P2pConnectMode.ADDRESS,
                adapter.connectCalls[0].mode
            )
            assertFalse(adapter.connectCalls[0].discoveryRunningAtCall)
            assertFalse(footprint.peerListClearedOnStop)
            assertFalse(store.isPeerListClearedOnStopRemembered())
        }

    @Test
    fun `flow reports refused round when scan was refused on a non-DIRECT dash without failing immediately`() =
        kotlinx.coroutines.runBlocking {
            val store = InMemoryQuirkStore()
            val footprint = TBoxWifiDirectConnector.P2pJoinFootprint()
            val adapter = FakeP2pRoundAdapter(
                footprint = footprint,
                peerToDiscover = null,
                peersAfterStop = emptyList(),
                credentialsSupported = false,
                refuseScan = true
            )

            val reason = TBoxWifiDirectConnector.runAttemptJoin(
                ssid = "qj-5G-e4d8",
                wpsPin = null,
                footprint = footprint,
                quirkStore = store,
                adapter = adapter
            )

            assertEquals(android.net.wifi.p2p.WifiP2pManager.ERROR, reason)
            assertNull(adapter.outcomeError)
            assertTrue(adapter.connectCalls.isEmpty())
        }
}
