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
    fun `keeps discovery running on PIN joins or phones known to clear their peer list on stop`() {
        assertTrue(
            TBoxWifiDirectConnector.shouldStopDiscoveryBeforeConnect(
                wpsPin = null,
                knownPeerListClearedOnStop = false
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldStopDiscoveryBeforeConnect(
                wpsPin = "12345678",
                knownPeerListClearedOnStop = false
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldStopDiscoveryBeforeConnect(
                wpsPin = null,
                knownPeerListClearedOnStop = true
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
    fun `forgets peer-list quirk on rejected or BUSY kept-discovery address connect, never when peer is null`() {
        assertTrue(
            TBoxWifiDirectConnector.shouldForgetPeerListClearedOnStopOnConnect(
                keptDiscoveryForQuirk = true,
                attempt = 0,
                hasAddressPeer = true,
                connectReason = android.net.wifi.p2p.WifiP2pManager.ERROR
            )
        )
        assertTrue(
            TBoxWifiDirectConnector.shouldForgetPeerListClearedOnStopOnConnect(
                keptDiscoveryForQuirk = true,
                attempt = 0,
                hasAddressPeer = true,
                connectReason = android.net.wifi.p2p.WifiP2pManager.BUSY
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldForgetPeerListClearedOnStopOnConnect(
                keptDiscoveryForQuirk = true,
                attempt = 0,
                hasAddressPeer = true,
                connectReason = null
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldForgetPeerListClearedOnStopOnConnect(
                keptDiscoveryForQuirk = true,
                attempt = 0,
                hasAddressPeer = false,
                connectReason = android.net.wifi.p2p.WifiP2pManager.ERROR
            )
        )
        assertFalse(
            TBoxWifiDirectConnector.shouldForgetPeerListClearedOnStopOnConnect(
                keptDiscoveryForQuirk = false,
                attempt = 0,
                hasAddressPeer = true,
                connectReason = android.net.wifi.p2p.WifiP2pManager.ERROR
            )
        )
    }
}
