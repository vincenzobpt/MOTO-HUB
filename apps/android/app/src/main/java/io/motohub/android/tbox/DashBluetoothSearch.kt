// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import java.util.concurrent.ConcurrentHashMap

/**
 * Listens to every Bluetooth device nearby while [EcBtpNetLink]'s own scan hears nothing.
 *
 * That scan only reports devices advertising the service a Zontes S350 advertises, so a dash that
 * announces itself any other way was invisible and left no trace in the log (rider 85a1dfcc,
 * 2026-12-15: KTEY hardware behind a Carbit QR). Carbit scans with no filter at all.
 *
 * Hearing a device proves nothing, since headphones answer too. This class only says which ones are
 * worth asking; [EcBtpNetLink] connects and writes nothing until it has seen a dash's service there.
 */
@SuppressLint("MissingPermission")
internal class DashBluetoothSearch(
    context: Context,
    private val ssid: String,
    private val log: (String) -> Unit
) {
    /** What ranking needs to know about one device; no Android types, so it can be tested. */
    data class Sighting(
        val address: String,
        val name: String?,
        /** Null for a paired device that was not heard on the air. */
        val rssi: Int?,
        val bonded: Boolean,
        val connectable: Boolean,
        val advertised: String = "nothing"
    )

    private val adapter = context.applicationContext.getSystemService(BluetoothManager::class.java)?.adapter
    private val devices = ConcurrentHashMap<String, BluetoothDevice>()
    private val heard = ConcurrentHashMap<String, Sighting>()

    /** Guarded by this, as is [stopped]: [start] comes from a timer that can lose a race with [stop]. */
    private var scanner: BluetoothLeScanner? = null
    private var stopped = false

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val sighting = sightingOf(result)
            devices[sighting.address] = result.device
            heard[sighting.address] = sighting
        }

        override fun onScanFailed(errorCode: Int) {
            log("The search of every Bluetooth device nearby could not start (code $errorCode).")
        }
    }

    @Synchronized
    fun start() {
        if (stopped || scanner != null) return
        val leScanner = adapter?.bluetoothLeScanner ?: return
        // Not legacy-only and on every PHY, as Carbit asks: the default hides extended advertising.
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setLegacy(false)
            .setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
            .build()
        runCatching { leScanner.startScan(null, settings, callback) }
            .onSuccess {
                scanner = leScanner
                log("Nothing has answered yet; listening to every Bluetooth device nearby as well.")
            }
            .onFailure { log("The search of every Bluetooth device nearby could not start (${it.message}).") }
    }

    @Synchronized
    fun stop() {
        stopped = true
        scanner?.let { active -> runCatching { active.stopScan(callback) } }
        scanner = null
    }

    /** The devices worth asking, best first, after logging what was heard. See [rank]. */
    fun candidates(ownDashOnly: Boolean): List<BluetoothDevice> {
        val paired = runCatching { adapter?.bondedDevices }.getOrNull().orEmpty()
            .filterNot { heard.containsKey(it.address) }
            .map { device ->
                devices[device.address] = device
                Sighting(device.address, device.name, rssi = null, bonded = true, connectable = true)
            }
        val all = heard.values + paired
        val (dashes, others) = all.partition { isOwnDash(it, ssid) || looksLikeDash(it.name) }
        // Other people's devices are counted, never named: this log is sent to support.
        log(
            "Bluetooth search: " +
                dashes.joinToString("; ") { describe(it) }.ifEmpty { "no dashboard-like name" } +
                "; ${others.count { it.rssi != null }} other device(s) nearby."
        )
        return rank(all, ssid, ownDashOnly).mapNotNull { devices[it.address] }
    }

    /** [isOwnDash] for a device that was connected to, whether or not this search heard it. */
    fun isOwn(device: BluetoothDevice): Boolean = isOwnDash(
        heard[device.address] ?: Sighting(device.address, device.name, rssi = null, bonded = false, connectable = true),
        ssid
    )

    private fun sightingOf(result: ScanResult): Sighting {
        val record = result.scanRecord
        val advertised = record?.serviceUuids.orEmpty().map { it.toString() } +
            record?.serviceData?.keys.orEmpty().map { "data:$it" }
        return Sighting(
            address = result.device.address,
            name = record?.deviceName ?: runCatching { result.device.name }.getOrNull(),
            rssi = result.rssi,
            bonded = runCatching { result.device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false),
            connectable = result.isConnectable,
            advertised = advertised.joinToString(",").ifEmpty { "nothing" }
        )
    }

    private fun describe(sighting: Sighting): String =
        "${sighting.name ?: "unnamed"} (" +
            (sighting.rssi?.let { "${it}dBm, advertising ${sighting.advertised}" } ?: "paired, not heard on the air") + ")"

    companion object {
        /** A dash that uses the known service is found well within this, so it never gets here. */
        const val QUIET_BEFORE_SEARCH_MS = 5_000L

        const val MAX_CANDIDATES = 6
        private const val MIN_RSSI = -80

        /** `EC` and the last four bytes of the QR's address: how a code with no network name is saved. */
        private val QR_KEY = Regex("^EC([0-9A-F]{8})$", RegexOption.IGNORE_CASE)

        /** Bluetooth names dashboards have shown in field logs. */
        private val DASH_NAME =
            Regex("^(KTEY_|EY_|EC_|CFMOTO)|^(EC|KY|DY|ZT|ZS)[0-9A-F]{6}", RegexOption.IGNORE_CASE)

        /**
         * Whether a connect may go further than the filtered scan. A motorcycle that has connected
         * without this search keeps connecting exactly as it did: while other devices are being asked
         * nothing listens for it, and a bike switched on in that time would be picked up later.
         */
        fun appliesTo(connectedBefore: Boolean, foundBySearch: Boolean): Boolean = foundBySearch || !connectedBefore

        /** A scan that heard something, or a phone already hosting a network, has its answer. */
        fun asksNearby(scanFailure: Throwable?, hostsNetwork: Boolean): Boolean =
            scanFailure is DashNotHeardException && !hostsNetwork

        /**
         * Whether a dash answering as EyLink changes how this session talks. A recovery keeps the
         * family its session began with, and hosting a network for somebody else's motorcycle is
         * worse than not connecting.
         */
        fun switchesToEyLink(ownDash: Boolean, recovering: Boolean): Boolean = ownDash && !recovering

        fun looksLikeDash(name: String?): Boolean = name != null && DASH_NAME.containsMatchIn(name)

        /**
         * Whether a device is the motorcycle saved as [ssid]. Only the last three bytes of the QR's
         * address are compared, on the address or in the name: an S350 prints an address one digit
         * away from the one it answers on.
         */
        fun isOwnDash(sighting: Sighting, ssid: String): Boolean {
            if (ssid.isNotBlank() && sighting.name.equals(ssid, ignoreCase = true)) return true
            val tail = QR_KEY.find(ssid)?.groupValues?.get(1)?.takeLast(6) ?: return false
            return sighting.address.replace(":", "").endsWith(tail, ignoreCase = true) ||
                (looksLikeDash(sighting.name) && sighting.name.orEmpty().contains(tail, ignoreCase = true))
        }

        /**
         * This motorcycle, even when it says it accepts no connection (a dash already linked for calls
         * can, and is asked when it is not heard at all), then anything named like a dash, then strangers by signal strength. The
         * rider's own paired headphones and watches are never asked, and a recovery asks only for
         * its own motorcycle ([ownDashOnly]).
         */
        fun rank(sightings: List<Sighting>, ssid: String, ownDashOnly: Boolean): List<Sighting> =
            sightings
                .mapNotNull { sighting ->
                    when {
                        isOwnDash(sighting, ssid) -> 0 to sighting
                        ownDashOnly || !sighting.connectable || sighting.rssi == null || sighting.rssi < MIN_RSSI -> null
                        looksLikeDash(sighting.name) -> 1 to sighting
                        !sighting.bonded -> 2 to sighting
                        else -> null
                    }
                }
                .sortedWith(compareBy({ it.first }, { -(it.second.rssi ?: -127) }))
                .take(MAX_CANDIDATES)
                .map { it.second }
    }
}

/** The dash [DashBluetoothSearch] found for each motorcycle, so that the next connect asks it first. */
internal object FoundDashes {
    /** Kept beside the saved address because only the device itself knows what kind of address it is. */
    private val devices = ConcurrentHashMap<String, BluetoothDevice>()

    fun remember(context: Context, profileId: String, dash: BluetoothDevice) {
        devices[profileId] = dash
        preferences(context).edit().putString(profileId, dash.address).apply()
    }

    fun recall(context: Context, profileId: String): BluetoothDevice? = devices[profileId]
        ?: preferences(context).getString(profileId, null)?.let { address ->
            runCatching {
                context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(address)
            }.getOrNull()
        }

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences("dash_bluetooth_search", Context.MODE_PRIVATE)
}
