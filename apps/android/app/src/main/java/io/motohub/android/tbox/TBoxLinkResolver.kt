// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.SystemClock
import io.motohub.android.data.MotorcycleProfileStore
import io.motohub.android.session.MotorcycleProfile
import io.motohub.android.session.ProjectionEventLog
import io.motohub.android.session.TBoxConnectionMode
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Single decision point for how to reach a T-Box. A profile can explicitly select Auto, AP, or
 * Wi-Fi Direct, which is essential for dashboards that act as P2P Group Owners without exposing
 * a conventional access point.
 */
/**
 * A Wi-Fi Direct group formed and owned by another process, described well enough for this one to
 * use it without looking it up. Only the forming process can read the phone's own address inside
 * the group, so it travels across the bridge instead of being resolved twice.
 */
data class FormedP2pGroup(
    val localIpv4: Inet4Address,
    val groupOwnerIpv4: Inet4Address
)

object TBoxLinkResolver {

    /**
     * @param formedGroup a Wi-Fi Direct group ANOTHER process already formed and still owns,
     *   with the addresses it resolved there. Present only on the companion-app bridge; it makes
     *   this process adopt that group instead of joining one of its own, which it cannot do -
     *   see [TBoxWifiDirectConnector.adoptFormedGroup].
     */
    suspend fun connect(
        context: Context,
        networkConnector: TBoxNetworkConnector,
        profile: MotorcycleProfile,
        formedGroup: FormedP2pGroup? = null,
        recovering: Boolean = false
    ): Result<TBoxLink> =
        if (profile.connectionMode == TBoxConnectionMode.MYSPIN) {
            mySpinLink(context, networkConnector, profile)
        } else if (profile.connectionMode == TBoxConnectionMode.BLE_PROVISIONED &&
            profile.modelId == EyLinkProtocol.PROVISIONING_MODEL_ID
        ) {
            eyLinkBluetoothLink(context, profile)
        } else if (profile.connectionMode == TBoxConnectionMode.BLE_PROVISIONED) {
            searchedBluetoothLink(context, profile, recovering).recoverUnlessCancelled { bluetoothFailure ->
                // No dash answered the scan. The mirror of the PHONE_HOTSPOT fallback below, and it
                // exists for the same reason: a Carbit code that names no network reaches both the
                // dashes that hand their credentials over on Bluetooth and the dashes that print an
                // SSID and password for the rider to type, and nothing in the code tells them apart
                // (see TBoxQrPayload.parseProvisioningUrl). Sending the second kind down the
                // Bluetooth road and stopping there would have cost them a working pairing, so when
                // the radio finds nothing the network the rider hosts is tried after all.
                //
                // Only ever a second chance: a profile the rider set to this mode by hand, on a
                // phone with no hotspot up, still ends on the Bluetooth failure - hostedLink fails
                // too, and its message is the one that names the missing hotspot.
                if (bluetoothFailure is EcBtpNetLink.DashAnsweredFailure) throw bluetoothFailure
                ProjectionEventLog.record(
                    "NETWORK",
                    "No dash answered over Bluetooth (${bluetoothFailure.message}); trying a network " +
                        "this phone already hosts."
                )
                hostedLink(context).getOrElse { throw bluetoothFailure }
            }
        } else if (profile.connectionMode == TBoxConnectionMode.PHONE_HOTSPOT) {
            hostedLink(context).recoverUnlessCancelled { hostedFailure ->
                // Nothing is hosted. The dash's own access point is tried first now, but only on
                // proof that it HAS one - and that reordering is the whole of case 94e45e62.
                //
                // The Bluetooth detour below used to run first, unconditionally, on the promise
                // that it "only costs a scan". It does not. FALLBACK_SCAN_MILLIS shortens the
                // SCAN and nothing shortens what follows it, so the moment any dash answers the
                // advertisement, EcBtpNetLink.provision() spends a full EXCHANGE_TIMEOUT_MS on
                // it. A Zontes 125X sat behind a dash that advertised the EasyConn setup service
                // on every single connect and never once completed the handshake: ~51s before
                // this road was reached, every time, while the motorcycle's own ZT663590 was
                // broadcasting at -46dBm on 5180MHz. The rider gave up at 31s and reported that
                // the app no longer connected to a bike it had joined in 4796ms a day earlier.
                //
                // Narrow on purpose. A sighting proves this dash HAS an access point, so taking
                // it cannot be worse than provisioning a network for a dash that already has
                // one. Without that proof nothing changes: the Bluetooth road runs exactly as it
                // did, and a dash that can prove nothing still ends on the hotspot message.
                val sighted = sightAccessPoint(networkConnector, profile)
                if (sighted.evidence != AccessPointEvidence.NONE) {
                    accessPointFallback(context, networkConnector, profile, sighted.evidence).getOrThrow()
                } else {
                    // Before telling the rider to turn a hotspot on - which some dashes give them
                    // no credentials for - see whether this is a dash that hands its network over
                    // on Bluetooth instead. It creates nothing unless a dash actually answers and
                    // asks for a network.
                    bluetoothProvisionedLink(context, FALLBACK_SCAN_MILLIS)
                        .recoverUnlessCancelled {
                            // Asked again rather than reused: the detour just spent seconds on the
                            // radio, and a scan Android was throttling when this connect started
                            // can have refreshed in the meantime.
                            val afterBluetooth = sightAccessPoint(networkConnector, profile)
                            if (afterBluetooth.evidence == AccessPointEvidence.NONE) {
                                declineAccessPoint(networkConnector, profile, afterBluetooth.broadcasting)
                                throw hostedFailure
                            }
                            accessPointFallback(
                                context,
                                networkConnector,
                                profile,
                                afterBluetooth.evidence
                            ).getOrThrow()
                        }
                        .getOrThrow()
                }
            }
        } else if (usesWifiDirect(profile)) {
            ProjectionEventLog.record(
                "NETWORK",
                "Connecting to ${profile.ssid} through Wi-Fi Direct (${profile.connectionMode})" +
                    if (formedGroup != null) ", adopting the group the companion app formed." else "."
            )
            if (formedGroup != null) {
                TBoxWifiDirectConnector(context)
                    .adoptFormedGroup(profile, formedGroup.localIpv4, formedGroup.groupOwnerIpv4)
                    .map { it }
            } else {
                TBoxWifiDirectConnector(context).connect(profile).map { it }
            }
        } else {
            ProjectionEventLog.record(
                "NETWORK",
                "Connecting to ${profile.ssid} through the Wi-Fi access-point transport (${profile.connectionMode})."
            )
            networkConnector.connect(profile).map { TBoxLink.Infrastructure(it) }
        }

    /**
     * Recovery variant: reuse a still-alive infrastructure network before reconnecting.
     *
     * @param currentLink the link the session being recovered was using, when there is one. A
     *   Wi-Fi Direct group formed by the companion app must be re-adopted, never rejoined: this
     *   process cannot form or resolve one, so a rejoin here is the "connect() failed: internal
     *   error" storm the watchdog used to produce on every recovery of a handed-over session.
     */
    suspend fun reacquire(
        context: Context,
        networkConnector: TBoxNetworkConnector,
        profile: MotorcycleProfile,
        awaitNetworkMillis: Long,
        currentLink: TBoxLink? = null,
        attempt: Int = 1
    ): TBoxLink {
        // A network the phone hosts is still there after a session-level failure: the hotspot did
        // not go anywhere, and on a Bluetooth-provisioned dash tearing it down and building it
        // again would put the dash through the whole pairing exchange for nothing.
        if (currentLink is TBoxLink.PhoneHotspot && reusesHostedLink(profile, attempt)) return currentLink
        // The profile alone cannot name the network to rejoin: a Bluetooth-provisioned dash has to be told it
        // again, and without the Bluetooth link the transport's stop() closed, a mySPIN dash neither keeps nor
        // announces its Wi-Fi (this profile's ssid is a Bluetooth name). The old link is not disconnected: a
        // Wi-Fi Direct group still up is adopted by the join, and removing it first gets the next join refused
        // (see RecoveryLinkHolder).
        if (reconnectsFromScratch(profile)) {
            return if (profile.connectionMode == TBoxConnectionMode.MYSPIN) {
                mySpinLink(context, networkConnector, profile, credentialsWaitMillis = awaitNetworkMillis)
            } else {
                connect(context, networkConnector, profile, recovering = true)
            }.getOrThrow()
        }
        if (usesWifiDirect(profile)) {
            val handedOver = (currentLink as? TBoxLink.WifiDirect)?.takeIf { it.formedElsewhere }
            if (handedOver != null) {
                return TBoxWifiDirectConnector(context)
                    .adoptFormedGroup(profile, handedOver.bindIp, handedOver.gatewayIp)
                    .getOrThrow()
            }
            // A P2P group has no ConnectivityManager-visible network to await; rejoin directly.
            return TBoxWifiDirectConnector(context).connect(profile).getOrThrow()
        }
        val network = networkConnector.currentNetwork()
            ?: networkConnector.awaitNetworkAvailable(awaitNetworkMillis)
            ?: networkConnector.connect(profile).getOrThrow()
        return TBoxLink.Infrastructure(network)
    }

    /** Whether a recovery runs the whole connect again, because the profile alone cannot name the network to rejoin. */
    internal fun reconnectsFromScratch(profile: MotorcycleProfile): Boolean =
        profile.connectionMode == TBoxConnectionMode.BLE_PROVISIONED ||
            profile.connectionMode == TBoxConnectionMode.MYSPIN

    /**
     * Whether a recovery keeps the hotspot it already has. On a dash that is put on the network
     * over Bluetooth only the first attempt does: one that rebooted or dropped its Wi-Fi never
     * rejoins by itself, and the reused link left every attempt sweeping an empty hotspot until
     * the give-up (rider 8f15e4d6, 2026-11-05). EyLink keeps it for two: KTEY recoveries that
     * worked (105 of 190, field logs to 2026-11-29) had at most one failed attempt, and none of
     * the 61 that failed twice came back. Later attempts pair again, which the old link's
     * Bluetooth connection would block - a dash with a phone connected stops advertising - so the
     * pairing releases it first.
     */
    internal fun reusesHostedLink(profile: MotorcycleProfile, attempt: Int): Boolean = when {
        profile.connectionMode != TBoxConnectionMode.BLE_PROVISIONED -> true
        profile.modelId == EyLinkProtocol.PROVISIONING_MODEL_ID -> attempt <= 2
        else -> attempt <= 1
    }

    /**
     * Public so a caller can find out which transport a profile will take *before* asking for it.
     * PRO needs this: it has to form the Wi-Fi Direct group in its own process before handing the
     * connect to CORE (Android only grants a P2P join to a caller with a visible activity), while
     * the access-point join still happens inside CORE. The two paths also differ in their
     * permission gate, so PRO has to know which one it is about to trigger.
     */
    fun usesWifiDirect(profile: MotorcycleProfile): Boolean = when (profile.connectionMode) {
        TBoxConnectionMode.WIFI_DIRECT -> true
        // THINKERRIDE inverts the TCP roles, but the Wi-Fi join itself is a plain access-point
        // request — the dash's AP is ordinary WPA2, so it rides the infrastructure path here.
        TBoxConnectionMode.ACCESS_POINT,
        TBoxConnectionMode.PHONE_HOTSPOT,
        TBoxConnectionMode.BLE_PROVISIONED,
        TBoxConnectionMode.THINKERRIDE -> false
        // Decided at connect time by the dash itself, over Bluetooth; see mySpinLink.
        TBoxConnectionMode.MYSPIN -> false
        TBoxConnectionMode.AUTO -> TBoxWifiDirectConnector.isWifiDirectSsid(profile.ssid)
    }

    /**
     * The Ducati Connect road: Bluetooth first, then whatever Wi-Fi the dash names. The control
     * link stays open in [MySpinBluetoothLink.current] for the transport, and is closed here only
     * when the Wi-Fi join fails; otherwise the transport's stop() ends it with the session.
     *
     * A dash that hands over a Wi-Fi Direct PIN is joined with it (see
     * [TBoxWifiDirectConnector]'s wpsPin); every other one by push button.
     */
    private suspend fun mySpinLink(
        context: Context,
        networkConnector: TBoxNetworkConnector,
        profile: MotorcycleProfile,
        credentialsWaitMillis: Long? = null
    ): Result<TBoxLink> {
        // A link MySpinStandby opened when the bike connected is adopted, credentials and all:
        // a second RFCOMM service would only compete with it for the dash.
        val standby = MySpinBluetoothLink.current?.takeIf { it.isOpen && it.servesDevice(profile.ssid) }
        val control = standby ?: MySpinBluetoothLink(context, profile.ssid, MySpinBluetoothLink.regionCode()).also {
            MySpinBluetoothLink.install(it)
        }
        if (standby != null) {
            standby.adopt()
            ProjectionEventLog.record(
                "NETWORK",
                "Reusing the Bluetooth link opened when the motorcycle connected" +
                    if (standby.hasCredentials) "; the dash already handed over its Wi-Fi." else "."
            )
        } else if (MySpinBluetoothLink.isBmw(profile.ssid)) {
            ProjectionEventLog.record("NETWORK", "Connecting to the BMW TFT \"${profile.ssid}\" over Bluetooth (Ice).")
        } else {
            ProjectionEventLog.record(
                "NETWORK",
                "Waiting for the dash \"${profile.ssid}\" on Bluetooth; choose ${MySpinBluetoothLink.dashServiceName(profile.ssid)} on the dash."
            )
        }
        suspend fun handOver() = control.awaitCredentials { ownWifiDirectName(context) }
        // A recovery bounds this wait: the link alone waits 20 min, and the recovery loops read their deadline only
        // between attempts. withTimeoutOrNull, because those loops take a timeout exception for a cancel.
        val received = if (credentialsWaitMillis == null) {
            handOver()
        } else {
            withTimeoutOrNull(credentialsWaitMillis) { handOver() } ?: Result.failure(
                IOException("the dash did not hand over its Wi-Fi over Bluetooth within ${credentialsWaitMillis / 1_000L} s")
            )
        }
        val credentials = received
            .getOrElse { failure ->
                MySpinBluetoothLink.closeCurrent()
                return Result.failure(failure)
            }
        val joined = when (credentials) {
            is MySpinBluetoothLink.Credentials.AccessPoint -> {
                ProjectionEventLog.record(
                    "NETWORK",
                    "The dash named its access point ${credentials.ssid} (${credentials.frequencyBand}); joining it."
                )
                networkConnector.connect(
                    profile.copy(
                        ssid = credentials.ssid,
                        password = credentials.password,
                        connectionMode = TBoxConnectionMode.ACCESS_POINT
                    )
                ).map { TBoxLink.Infrastructure(it) }
            }
            is MySpinBluetoothLink.Credentials.WifiDirect -> {
                val how = if (credentials.pin != null) "with the PIN it gave" else "by push button"
                ProjectionEventLog.record(
                    "NETWORK",
                    "The dash asked for Wi-Fi Direct with ${credentials.deviceName}; joining it $how."
                )
                TBoxWifiDirectConnector(context, wpsPin = credentials.pin).connect(
                    profile.copy(ssid = credentials.deviceName, password = "", connectionMode = TBoxConnectionMode.WIFI_DIRECT)
                ).map { it }
            }
        }
        return joined.onFailure { MySpinBluetoothLink.closeCurrent() }
    }

    /** This phone's own Wi-Fi Direct name, which a push-button request to the dash has to carry. */
    @SuppressLint("MissingPermission")
    internal suspend fun ownWifiDirectName(context: Context): String? = runCatching {
        withTimeoutOrNull(WIFI_DIRECT_NAME_TIMEOUT_MS) {
            val manager = context.getSystemService(WifiP2pManager::class.java) ?: return@withTimeoutOrNull null
            val channel = manager.initialize(context, context.mainLooper, null) ?: return@withTimeoutOrNull null
            try {
                suspendCancellableCoroutine<String?> { continuation ->
                    manager.requestDeviceInfo(channel) { device -> continuation.resume(device?.deviceName) }
                }
            } finally {
                channel.close()
            }
        }
    }.getOrNull()

    /**
     * [bluetoothProvisionedLink], and when its scan heard no dash at all, the other Bluetooth devices
     * around, one at a time: see [DashBluetoothSearch]. A dash found that way is asked first from then on.
     */
    private suspend fun searchedBluetoothLink(
        context: Context,
        profile: MotorcycleProfile,
        recovering: Boolean
    ): Result<TBoxLink> {
        val found = FoundDashes.recall(context, profile.id)
        val connectedBefore = TBoxCapabilityStore(context).load(profile) != null
        if (!DashBluetoothSearch.appliesTo(connectedBefore, foundBySearch = found != null)) {
            return bluetoothProvisionedLink(context)
        }
        val search = DashBluetoothSearch(context, profile.ssid) { ProjectionEventLog.record("PAIRING", it) }

        /** Null when there is nothing for this motorcycle on [device]. */
        suspend fun ask(device: BluetoothDevice): Result<TBoxLink>? {
            val asked = bluetoothProvisionedLink(context, candidate = device)
            return when (val refusal = asked.exceptionOrNull()) {
                null -> asked.also { FoundDashes.remember(context, profile.id, device) }
                is CancellationException -> throw refusal
                is EcBtpNetLink.DashAnsweredFailure -> asked
                is EcBtpNetLink.EyLinkDashFound -> eyLinkIfOwn(context, profile, device, search, recovering)
                else -> null
            }
        }

        if (found != null) {
            if (recovering) {
                TBoxSessionRegistry.releaseRetainedLink()
                delay(RECONNECT_PAUSE_MILLIS)
            }
            ask(found)?.let { return it }
        }
        val scanned = bluetoothProvisionedLink(context, search = search)
        val failure = scanned.exceptionOrNull() ?: return scanned
        val hosting = hostsNetwork(context)
        if (failure is EcBtpNetLink.EyLinkDashFound && !hosting) {
            return eyLinkIfOwn(context, profile, failure.device, search, recovering) ?: scanned
        }
        if (!DashBluetoothSearch.asksNearby(failure, hosting)) return scanned

        val deadline = SystemClock.elapsedRealtime() + CANDIDATES_BUDGET_MILLIS
        for (device in search.candidates(ownDashOnly = recovering)) {
            if (SystemClock.elapsedRealtime() >= deadline) break
            if (device.address != found?.address) ask(device)?.let { return it }
        }
        return scanned
    }

    /** For this session only: the saved motorcycle keeps what its QR said. Null when it must not switch. */
    private suspend fun eyLinkIfOwn(
        context: Context,
        profile: MotorcycleProfile,
        dash: BluetoothDevice,
        search: DashBluetoothSearch,
        recovering: Boolean
    ): Result<TBoxLink>? {
        if (!DashBluetoothSearch.switchesToEyLink(search.isOwn(dash), recovering)) return null
        ProjectionEventLog.record("PAIRING", "This dashboard answers as EyLink although its code is an EasyConn one; switching to it.")
        FoundDashes.remember(context, profile.id, dash)
        // A profile pinned by hand would win over the family the dash has just shown.
        return eyLinkBluetoothLink(
            context,
            profile.copy(modelId = EyLinkProtocol.PROVISIONING_MODEL_ID, profileOverrideKey = null)
        ).recoverUnlessCancelled { failure ->
            // The network just hosted for it can still be visible; nobody must sweep it for an EasyConn dash.
            throw EcBtpNetLink.DashAnsweredFailure(failure)
        }
    }

    private fun hostsNetwork(context: Context): Boolean =
        TBoxHotspotScan.tetheringSubnets(
            TBoxHotspotScan.snapshotInterfaces(),
            addressesTheNetworkStackIsUsing(context)
        ).isNotEmpty()

    /** The EyLink counterpart of [bluetoothProvisionedLink]; see [EyLinkBleLink]. */
    private suspend fun eyLinkBluetoothLink(context: Context, profile: MotorcycleProfile): Result<TBoxLink> {
        // As in [bluetoothProvisionedLink]: what a recovery still holds keeps the dash from advertising.
        TBoxSessionRegistry.releaseRetainedLink()
        val known = FoundDashes.recall(context, profile.id)
        // Not scanned for, so the link that just closed is followed at once, which Android refuses for a moment.
        if (known != null) delay(RECONNECT_PAUSE_MILLIS)
        val link = EyLinkBleLink(context) { message -> ProjectionEventLog.record("EYLINK", message) }
        return link.provision(profile.ssid, known = known).map { provisioned ->
            ProjectionEventLog.record(
                "NETWORK",
                "${provisioned.dashName} is on the network this phone is hosting " +
                    "(${provisioned.subnet.interfaceName}), at ${provisioned.dashIp.hostAddress}."
            )
            TBoxLink.PhoneHotspot(provisioned.subnet, provisioned.dashIp, link::close, motorcycle = profile)
        }
    }

    /**
     * Puts a dash onto a network the app itself hosts, over Bluetooth.
     *
     * The whole exchange lives in [EcBtpNetLink]; what belongs here is what happens to it
     * afterwards. Both the hotspot and the BLE link have to outlive this call - the network exists
     * only while the reservation is held - so they are handed to the link's release, which the
     * session calls on disconnect. A failure releases them here instead, because a hotspot left
     * running after a failed connect is a radio the rider never asked to have on.
     */
    private suspend fun bluetoothProvisionedLink(
        context: Context,
        scanTimeoutMillis: Long = EcBtpNetLink.SCAN_TIMEOUT_MS,
        search: DashBluetoothSearch? = null,
        candidate: BluetoothDevice? = null
    ): Result<TBoxLink> {
        // A hotspot a recovery still holds makes Android refuse this one ("this app already has
        // one"), and its Bluetooth link keeps the dash from advertising.
        TBoxSessionRegistry.releaseRetainedLink()
        val hotspot = PreferredHostedNetwork(context) { message ->
            ProjectionEventLog.record("NETWORK", message)
        }
        val link = EcBtpNetLink(
            context,
            { message -> ProjectionEventLog.record("PAIRING", message) },
            hotspot,
            search = search,
            candidate = candidate
        )
        val provisioned = try {
            link.provision(scanTimeoutMillis)
        } catch (cancellation: CancellationException) {
            // The network may already be up by now, and nobody else can take it back down.
            link.close()
            hotspot.close()
            throw cancellation
        }.getOrElse { failure ->
            link.close()
            hotspot.close()
            return Result.failure(failure)
        }
        ProjectionEventLog.record(
            "NETWORK",
            "${provisioned.dashName} is on the network this phone is hosting " +
                "(${provisioned.subnet.interfaceName} ${provisioned.subnet.localAddress.hostAddress}/" +
                "${provisioned.subnet.prefixLength})" +
                (provisioned.dashIp?.let { ", at ${it.hostAddress}" } ?: ", address not reported") +
                (provisioned.dashModelId?.let { "; modelId=$it" } ?: "") + "."
        )
        return Result.success(
            TBoxLink.PhoneHotspot(
                subnet = provisioned.subnet,
                peerHint = provisioned.dashIp,
                release = {
                    link.close()
                    hotspot.close()
                }
            )
        )
    }

    /**
     * How long the phone-hotspot fallback scans before giving up on Bluetooth.
     *
     * Shorter than a deliberate Bluetooth connect on purpose. Here the rider has most likely just
     * forgotten to turn their hotspot on, and used to be told so instantly; a dash that is on and
     * advertising shows up in the first seconds, so this buys the other kind of rider a chance
     * without making everyone else wait out a full scan for a message they already know.
     */
    private const val FALLBACK_SCAN_MILLIS = 6_000L

    /** No further device is asked after this; the one in progress still finishes. */
    private const val CANDIDATES_BUDGET_MILLIS = 18_000L

    private const val RECONNECT_PAUSE_MILLIS = 1_000L

    private const val WIFI_DIRECT_NAME_TIMEOUT_MS = 5_000L

    private const val FALLBACK_PREFERENCES = "tbox_access_point_fallback"
    private const val FALLBACK_KEY_PREFIX = "streak_"

    /**
     * Consecutive access-point joins won by the fallback before the saved PHONE_HOTSPOT mode is
     * corrected. Two, not one: a single win can be a dash that happened to be in the middle of a
     * mode change, and a mode the rider chose deserves more than one sample before it is
     * overwritten. Not more than two either - every extra one is another ride spent looking for
     * a hotspot that is never going to be there.
     */
    private const val AP_FALLBACKS_BEFORE_REWRITE = 2

    /**
     * There is nothing to connect *to* in hotspot mode - the rider has already turned tethering on
     * by hand, because Android does not let an app create a hotspot with the SSID and password the
     * dash dictates. All this does is find the interface hosting it, so discovery knows which
     * subnet the dash is sitting on.
     *
     * Failing with a rider-readable message matters more here than anywhere else: "no hotspot
     * found" is something they can act on immediately, and it is by far the likeliest mistake.
     */
    private fun hostedLink(context: Context): Result<TBoxLink> {
        // Passing what the phone is *using* is not optional, though it was for a long time: the
        // parameter existed and the only production caller left it empty, so the rider's home
        // Wi-Fi (`wlan0`, a private /24 like any hotspot) was a candidate on equal footing with
        // the interface the dash was actually on. See TBoxHotspotScan.PEER_LINK_PREFIXES for the
        // log that showed it, and isHostedName() for why this can never eat a real SoftAP.
        val inUse = addressesTheNetworkStackIsUsing(context)
        val subnets = TBoxHotspotScan.tetheringSubnets(TBoxHotspotScan.snapshotInterfaces(), inUse)
        val subnet = subnets.firstOrNull()
            ?: return Result.failure(
                IllegalStateException(
                    "This motorcycle expects your phone to host the network, but no hotspot is " +
                        "running. Turn on the Android hotspot with the exact Ssid and Password " +
                        "the dash is showing, then connect again."
                )
            )
        // Naming every candidate, not counting them. A mailed-in log that says "2 candidate
        // interfaces" cannot tell us whether the right one was even on the list; one that says
        // "p2p0, wlan2" answers it in a glance.
        ProjectionEventLog.record(
            "NETWORK",
            "Phone-hosted transport: dash expected on ${subnet.localAddress.hostAddress}/" +
                "${subnet.prefixLength} via ${subnet.interfaceName}" +
                if (subnets.size > 1) {
                    " (chosen from ${subnets.joinToString { it.interfaceName }})."
                } else {
                    "."
                }
        )
        // Who is actually on that subnet is the other half of the answer, and the half no rider
        // log has ever carried: a sweep that finds nothing looks identical whether the dash never
        // joined the hotspot or joined it and stayed quiet. Best-effort, and it says so when the
        // platform refuses - see TBoxHotspotScan.neighbours.
        ProjectionEventLog.record("NETWORK", TBoxHotspotScan.describeNeighbours(subnet.interfaceName))
        return Result.success(TBoxLink.PhoneHotspot(subnet))
    }

    /**
     * What [sightAccessPoint] found, and the raw scan answer behind it.
     *
     * [broadcasting] travels with the verdict because [declineAccessPoint] needs to tell two very
     * different silences apart: a scan that ran and did not see the dash, and a scan Android
     * handed back empty. [AccessPointEvidence.NONE] alone cannot.
     */
    private data class ApSighting(
        val evidence: AccessPointEvidence,
        val broadcasting: Boolean?
    )

    /**
     * What this phone can prove, right now, about the profile's dash having an access point of
     * its own.
     *
     * Split out of [accessPointFallback] so the question can be asked BEFORE the Bluetooth detour
     * as well as after it. It is cheap - three local reads, no radio work this app has not
     * already done - while the detour it is now allowed to skip is anything but; see the comment
     * on the PHONE_HOTSPOT branch of [connect].
     */
    private fun sightAccessPoint(
        networkConnector: TBoxNetworkConnector,
        profile: MotorcycleProfile
    ): ApSighting {
        // The scan is not the only evidence, and it is not the best one. A network this connector
        // is STILL HOLDING for this very SSID is the dash's access point, joined and measurable,
        // and no scan throttle can withdraw it - so it is asked first and the scan is not asked
        // at all when it answers.
        //
        // Rider 6e77dcf7 (samsung SM-S948B, CFMOTO6627, 2026-09-06) is what this costs. Seven
        // times in three minutes - 11:00:58, 11:00:59, 11:01:00, 11:03:04, 11:03:11, 11:03:12,
        // 11:03:15 - this road was declined with "no usable scan at all" while network 266 for
        // CFMOTO6627 was held, process-bound, and had measured -41dBm on 5180MHz 840ms earlier
        // through this same connector. `getScanResults` returned zero networks each time: Android
        // throttles it hard, and the rider had switched modes ten times in twelve minutes. In the
        // same window the fallback WON three times - 11:00:44, 11:01:05, 11:01:09 - each time by
        // reusing that identical network in milliseconds. Same state, opposite outcome, decided
        // by nothing but whether a throttled list happened to be non-empty on that call.
        //
        // 98 occurrences of the resulting "turn your hotspot on" in one report, the most of any
        // installation that has ever logged it.
        val holdsNetwork = networkConnector.isHuntingFor(profile.ssid) &&
            networkConnector.currentNetwork() != null
        // Asked before the scan, and for the same reason the held network is: it cannot be
        // throttled away. A dash the rider joined from Android's own Wi-Fi settings belongs to no
        // request this connector made, so isHuntingFor cannot see it - and rider f27f3825 sat
        // exactly there, hotspot up and associated to his dash's access point at the same time,
        // while every getScanResults call came back empty.
        val associatedToSsid = if (holdsNetwork) false else networkConnector.isAssociatedTo(profile)
        val broadcasting = if (holdsNetwork || associatedToSsid) {
            null
        } else {
            networkConnector.isDashBroadcasting(profile)
        }
        return ApSighting(
            evidence = accessPointEvidence(holdsNetwork, associatedToSsid, broadcasting),
            broadcasting = broadcasting
        )
    }

    /**
     * Records why the access-point road stayed shut, on the way to failing with the hotspot
     * message the rider is about to read.
     *
     * The silence here was a hole. Five identical "no hotspot is running" errors in a rider log
     * (samsung SM-S948B, qj-5G-d8cf, 2026-08-23) said nothing about whether this road had even
     * been considered, let alone which of its two answers had closed it - and those two answers
     * point at opposite problems. The snapshot is the same one the access-point join records
     * before it starts, so a hotspot-mode log finally carries the scan a Wi-Fi-client dash would
     * be found in.
     */
    private fun declineAccessPoint(
        networkConnector: TBoxNetworkConnector,
        profile: MotorcycleProfile,
        broadcasting: Boolean?
    ) {
        networkConnector.logVisibleApSnapshot(profile)
        ProjectionEventLog.record(
            "NETWORK",
            "Staying on the phone-hosted transport: the access-point fallback only runs on a " +
                "positive sighting, and " +
                if (broadcasting == false) {
                    "${profile.ssid} was not in the phone's latest scan."
                } else {
                    "this phone handed back no usable scan at all."
                }
        )
    }

    /**
     * Takes the access-point road after the phone-hosted one led nowhere, but only on proof that
     * the dash is broadcasting.
     *
     * PHONE_HOTSPOT is a one-way door today, and that is the defect: HubViewModel offers the
     * mode after a single failed join, saves it, and nothing ever offers the way back. A rider
     * whose dash has a perfectly good access point - one transient timeout ago - is then told to
     * turn on a hotspot forever. Field log 2026-08-06 (OnePlus CPH2653, EASYCONN_5G-F3116E): every
     * connect from the saved profile failed instantly with "no hotspot is running" while, in the
     * same log and the same minute, an AUTO-mode profile joined the same dash's AP, resolved it
     * over NSD and reached READY.
     *
     * Deliberately narrow. It runs only on evidence that this dash HAS an access point - a
     * network still held for its SSID, or a scan that actually saw it - which [sightAccessPoint]
     * gathers and the caller checks, so that an unknown answer leaves the original hotspot
     * message standing: "turn your hotspot on" is the right advice for the rider whose dash
     * really is a Wi-Fi client. See [accessPointEvidence] and [declineAccessPoint].
     *
     * It used to stop there, on the rule that a mode the rider chose is theirs to keep. That rule
     * cost field log 6662-E47B-06D0 three weeks: a CFMOTO 800MT-X saved as PHONE_HOTSPOT on
     * 2026-08-21 after one timed-out join, still saved that way on 2026-09-04, with every single
     * connect in between taking this fallback and reaching the dash's access point. The advice
     * to change it back was written into a log the rider never reads, and there is no screen that
     * can act on it either - see [io.motohub.android.feature.home.HubViewModel]'s one-way
     * phone-hotspot offer. So the streak below rewrites the mode, and the rule survives where it
     * was actually protecting someone: a hotspot-only dash has no access point to join, so it can
     * never produce even one success here, let alone [AP_FALLBACKS_BEFORE_REWRITE] in a row.
     *
     * That streak only counts what this road actually wins, which is why case 94e45e62 sat
     * outside it for three days: the road was reached once, at the instant the rider cancelled,
     * and died 9ms later without a win to count. Both halves of that are fixed above - the
     * sighting now runs before the Bluetooth detour, and [recoverUnlessCancelled] keeps a cancel
     * from being mistaken for a road worth retrying.
     */
    private suspend fun accessPointFallback(
        context: Context,
        networkConnector: TBoxNetworkConnector,
        profile: MotorcycleProfile,
        evidence: AccessPointEvidence
    ): Result<TBoxLink> {
        ProjectionEventLog.record(
            "NETWORK",
            (
                when (evidence) {
                    AccessPointEvidence.HELD_NETWORK ->
                        "No hosted network, but this phone is already on ${profile.ssid}'s access " +
                            "point - taking it instead."
                    AccessPointEvidence.ASSOCIATED_SSID ->
                        "No hosted network, but this phone is associated to ${profile.ssid} right " +
                            "now - the dash has an access point and is on it, so taking that road " +
                            "instead of waiting for a scan Android is throttling."
                    else ->
                        "No hosted network, but ${profile.ssid} is broadcasting - joining its " +
                            "access point instead."
                }
                ) + " This motorcycle is saved as \"My phone hosts the hotspot\"; if the " +
                "access point keeps working, change the mode in manual pairing to skip this step."
        )
        return networkConnector.connect(profile)
            .onFailure { forgetAccessPointFallback(context, profile) }
            .onSuccess { noteAccessPointFallback(context, profile) }
            .map { TBoxLink.Infrastructure(it) }
    }

    /**
     * Counts the access-point joins this fallback has won in a row for one motorcycle and, once
     * they amount to proof rather than a coincidence, moves the saved profile off PHONE_HOTSPOT.
     *
     * [TBoxConnectionMode.AUTO], not ACCESS_POINT: it is what scanning the dash's own QR would
     * have written, and it keeps the DIRECT- detection a bare ACCESS_POINT would throw away.
     *
     * Saved with `makeActive = false`, because being reached over the bridge does not make a
     * motorcycle the one the rider is looking at. The rewrite lands in storage, so it takes
     * effect on the next load rather than in this session's in-memory profile - the mode is only
     * read when a connect starts, and this connect has already made its choice.
     */
    private fun noteAccessPointFallback(context: Context, profile: MotorcycleProfile) {
        val preferences = context.applicationContext
            .getSharedPreferences(FALLBACK_PREFERENCES, Context.MODE_PRIVATE)
        val key = FALLBACK_KEY_PREFIX + profile.id
        val streak = preferences.getInt(key, 0) + 1
        if (streak < AP_FALLBACKS_BEFORE_REWRITE) {
            preferences.edit().putInt(key, streak).apply()
            ProjectionEventLog.record(
                "NETWORK",
                "${profile.ssid} answered on its access point while saved as \"My phone hosts " +
                    "the hotspot\" ($streak of $AP_FALLBACKS_BEFORE_REWRITE in a row). One more " +
                    "and MOTO-HUB will correct the saved mode by itself."
            )
            return
        }
        val corrected = profile.copy(connectionMode = TBoxConnectionMode.AUTO)
        val failure = MotorcycleProfileStore(context)
            .save(corrected, makeActive = false)
            .exceptionOrNull()
        if (failure != null) {
            // Left counting: a storage failure is not a reason to stop believing the evidence,
            // and the next successful join tries the same correction again.
            ProjectionEventLog.warning(
                "NETWORK",
                "Could not correct the saved connection mode for ${profile.ssid}: ${failure.message}"
            )
            return
        }
        preferences.edit().remove(key).apply()
        ProjectionEventLog.record(
            "NETWORK",
            "${profile.ssid} has now been reached on its own access point " +
                "$AP_FALLBACKS_BEFORE_REWRITE times in a row while saved as \"My phone hosts " +
                "the hotspot\". Correcting the saved mode to Auto, so future connections stop " +
                "looking for a hotspot first."
        )
    }

    /** One failed access-point join ends the streak: only consecutive wins are evidence. */
    private fun forgetAccessPointFallback(context: Context, profile: MotorcycleProfile) {
        context.applicationContext
            .getSharedPreferences(FALLBACK_PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .remove(FALLBACK_KEY_PREFIX + profile.id)
            .apply()
    }

    /** Moved to [TBoxHotspotScan.addressesInUse], which the Bluetooth setup path needs as well. */
    private fun addressesTheNetworkStackIsUsing(context: Context): Set<InetAddress> =
        TBoxHotspotScan.addressesInUse(context)
}

/**
 * [Result.recoverCatching] without the coroutine footgun.
 *
 * `runCatching` and everything built on it catch [Throwable], and a cancelled coroutine
 * throws one. So a recovery block written for "this road failed, try the other one" also runs
 * when the rider pressed Cancel - inside a job that is already cancelled, where the first
 * suspension point of the alternative road throws again immediately. The alternative is not
 * tried; it is spent.
 *
 * Case 94e45e62 is what that reads like in a log. HubViewModel.cancelConnection() cancelled
 * the connect job at 00:45:13.648. Ten milliseconds later the access-point fallback recorded
 * that it was joining ZT663590's access point - a dash measured at -46dBm on 5180MHz that
 * moment - and nine milliseconds after that the attempt ended as "T-Box AP connection failed:
 * A20 was cancelled". The rider's own cancel was reported back to them as a fault of the
 * motorcycle's access point, and the one road that would have worked was burned on a job that
 * could never carry it.
 *
 * At file scope, and internal, for the same reason [accessPointEvidence] is: it is a rule and
 * not plumbing, so a test can hold it to that rule with no coroutine and no Wi-Fi stack in
 * sight.
 */
internal inline fun <T> Result<T>.recoverUnlessCancelled(
    transform: (Throwable) -> T
): Result<T> {
    val failure = exceptionOrNull() ?: return this
    if (failure is CancellationException) throw failure
    return runCatching { transform(failure) }
}
/**
 * Which evidence, if any, opens the access-point road for a motorcycle saved as PHONE_HOTSPOT.
 *
 * Split out of [TBoxLinkResolver] because it is the whole of the decision and none of the
 * plumbing: the two roads that lead to the same join differ only in what they can prove, and a
 * rider log can be replayed against this without a Wi-Fi stack.
 */
internal enum class AccessPointEvidence {
    /**
     * A network this connector is still holding for the profile's SSID. Strictly stronger than a
     * sighting - the phone is not looking at the dash's access point, it is ON it - and immune to
     * the scan throttling that made [SCAN_SIGHTING] unavailable for minutes at a time.
     */
    HELD_NETWORK,

    /**
     * This phone is associated to the profile's SSID right now, through a join nothing in this
     * app asked for - Android's own Wi-Fi settings, or a network it reconnected to on its own.
     * Weaker than [HELD_NETWORK] only in that this connector does not own the network and may
     * have to re-request it; as evidence that the dash HAS an access point it is just as good,
     * and it is immune to the scan throttling that made [SCAN_SIGHTING] unavailable to rider
     * f27f3825 for the whole session (see [TBoxNetworkConnector.isAssociatedTo]).
     */
    ASSOCIATED_SSID,

    /** The dash was in the phone's latest Wi-Fi scan, and that scan was recent enough to count. */
    SCAN_SIGHTING,

    /** Neither. The hotspot message stands, and it is the right message for a Wi-Fi-client dash. */
    NONE
}

/**
 * @param associatedToSsid the phone is on the profile's network right now, by a join this app did
 *   not make. Asked before the scan for the same reason [holdsNetwork] is: it cannot be throttled
 *   away. Not consulted when [holdsNetwork] is true, which already implies it.
 * @param broadcasting the scan's answer, with null for "this phone handed back nothing usable".
 *   Not consulted at all when [holdsNetwork] or [associatedToSsid] is true, which is why null is
 *   the ordinary value there rather than a missing reading.
 */
internal fun accessPointEvidence(
    holdsNetwork: Boolean,
    associatedToSsid: Boolean,
    broadcasting: Boolean?
): AccessPointEvidence =
    when {
        holdsNetwork -> AccessPointEvidence.HELD_NETWORK
        associatedToSsid -> AccessPointEvidence.ASSOCIATED_SSID
        broadcasting == true -> AccessPointEvidence.SCAN_SIGHTING
        else -> AccessPointEvidence.NONE
    }
