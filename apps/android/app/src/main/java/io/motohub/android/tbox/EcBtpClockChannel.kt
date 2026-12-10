// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.tbox

import android.content.Context
import io.motohub.android.feature.settings.MotoHubSettings
import io.motohub.android.session.ProjectionEventLog

/**
 * Owns the one [EcBtpTimeLink] a session may have, so two callers with different timing can both
 * ask for it without either of them holding the reference.
 *
 * The timing is the whole reason this exists. A rider running CORE alone flips the switch in CORE's
 * own settings, so the transport reads a fresh value when it connects. A rider running ADVANCED
 * flips it there, and the companion's copy only reaches CORE inside `applyAndroidAutoSettings`,
 * which arrives *after* the T-Box connect - about six seconds after, in the log that exposed this.
 * With the link started only at connect, the first ride after enabling would do nothing at all and
 * the rider would reasonably report the feature as broken. So the transport opens it at connect and
 * the IPC bridge re-evaluates when the companion's value lands; whichever happens second is the one
 * that wins, and [refresh] is safe to call either way round.
 */
internal object EcBtpClockChannel {

    private val lock = Any()
    private var link: EcBtpTimeLink? = null

    /**
     * True while a session is running against a dash this channel may be used with.
     *
     * ThinkerRide (KOVE) dashes are excluded: they hold their own GATT connection and a second one
     * is a known way to destabilise the Android Bluetooth stack, which is the very thing those
     * dashes need to work at all.
     */
    private var eligible = false

    /** The dash's Wi-Fi name from the session's motorcycle profile; its Bluetooth names derive from it. */
    private var dashSsid: String? = null

    /** See [wifiClockOnly], for the dash of the session that is running. */
    private var dashWifiClockOnly = false

    /**
     * True for the dashboards whose clock is set over Wi-Fi alone: flavor 51 on channel 37504,
     * 37524, 37516 or 37512. They put the hours of their clock to 00 when a projection starts,
     * and one kept them only with the time sent over Wi-Fi and this link shut (confirmed on a
     * Benelli TRK 902 on 2026-12-10). So the link stays shut there, whatever the setting says.
     */
    fun wifiClockOnly(flavor: String?, channel: String?): Boolean =
        flavor == "51" && channel in WIFI_CLOCK_ONLY_CHANNELS

    private val WIFI_CLOCK_ONLY_CHANNELS = setOf("37504", "37524", "37516", "37512")

    /**
     * Called by the transport when a session starts, to say whether this dash qualifies.
     *
     * [capabilities] are the ones the motorcycle's last session saved, this session's CLIENT_INFO
     * not having arrived yet: a motorcycle's very first session is not covered by [wifiClockOnly].
     */
    fun onSessionStarted(
        context: Context,
        family: TBoxTransportFamily,
        ssid: String? = null,
        capabilities: TBoxCapabilities? = null
    ) {
        synchronized(lock) {
            eligible = family == TBoxTransportFamily.EASYCONN
            dashSsid = ssid
            dashWifiClockOnly = wifiClockOnly(capabilities?.flavor, capabilities?.channel)
            if (!eligible) {
                closeLocked()
                return
            }
        }
        refresh(context)
    }

    /**
     * Opens or closes the link to match the setting as it stands right now.
     *
     * Idempotent: calling it while the link is already open and still wanted leaves it alone, so
     * the companion re-pushing its settings at every session start does not churn the connection.
     */
    fun refresh(context: Context) {
        val setting = MotoHubSettings.bluetoothClockSync(context)
        synchronized(lock) {
            if (eligible && setting && dashWifiClockOnly) {
                ProjectionEventLog.record(
                    "TBOX",
                    "EC-BTP: this dashboard gets the time over Wi-Fi only; " +
                        "\"Set the dash clock over Bluetooth\" is ignored."
                )
            }
            val wanted = setting && !dashWifiClockOnly
            if (!eligible || !wanted) {
                if (link != null) {
                    ProjectionEventLog.record(
                        "TBOX",
                        "EC-BTP: Bluetooth dash-clock sync is off; closing the link."
                    )
                }
                closeLocked()
                return
            }
            if (link != null) return
            val opened = EcBtpTimeLink(
                context = context.applicationContext,
                log = { message -> ProjectionEventLog.record("TBOX", message) },
                dashNames = EcBtpTimeLink.dashBleNames(dashSsid)
            )
            link = opened
            runCatching { opened.start() }
                .onFailure {
                    ProjectionEventLog.warning("TBOX", "EC-BTP: the Bluetooth clock link could not start.", it)
                    closeLocked()
                }
        }
    }

    fun onSessionStopped() {
        synchronized(lock) {
            eligible = false
            closeLocked()
        }
    }

    private fun closeLocked() {
        link?.let { runCatching { it.close() } }
        link = null
    }
}
