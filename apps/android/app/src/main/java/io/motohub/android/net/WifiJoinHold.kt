// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.net

import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps MOTO-HUB from joining a motorcycle's Wi-Fi while a download needs the phone's own
 * connection.
 *
 * Asking Android for the dash's Wi-Fi (a WifiNetworkSpecifier, or a Wi-Fi Direct group) can take
 * the phone off the Wi-Fi it is on, and every socket on that network dies with "Software caused
 * connection abort". Inferred, not proven, for the app update: 29 failed downloads on 25 phones in
 * about five days of Sentry data, most cut off mid-file, and on one phone (CC60, 2026-11-10) the
 * T-Box Wi-Fi request and the aborted download landed in the same second.
 */
object WifiJoinHold {
    private val holders = AtomicInteger()
    private val deferredJoins = AtomicInteger()

    /** What a refused join tells the rider, through MotoHubStrings. */
    const val JOIN_REFUSED_MESSAGE =
        "An update is downloading. Connect to the motorcycle when it has finished."

    /** True while some download holds the motorcycle Wi-Fi joins off. */
    val isHeld: Boolean get() = holders.get() > 0

    suspend fun <T> hold(block: suspend () -> T): T {
        if (holders.incrementAndGet() == 1) deferredJoins.set(0)
        try {
            return block()
        } finally {
            holders.decrementAndGet()
        }
    }

    /** Called by a join that stood aside. True for the first one in this hold, so it is logged once. */
    fun noteDeferredJoin(): Boolean = deferredJoins.incrementAndGet() == 1

    /** How many joins stood aside during the current hold: the evidence the hold was needed. */
    fun deferredJoins(): Int = deferredJoins.get()
}
