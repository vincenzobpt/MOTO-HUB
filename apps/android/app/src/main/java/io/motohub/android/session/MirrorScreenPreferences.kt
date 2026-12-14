// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.session

import android.content.Context

/**
 * The phone's screen during mirroring, as the rider last chose it when Shizuku was there to keep it off.
 * A start with nobody to ask (autostart) uses it; screen off until a choice is made.
 */
object MirrorScreenPreferences {
    private const val PREFERENCES = "mirror_screen"
    private const val KEY_SCREEN_OFF = "screen_off"

    fun screenOff(context: Context): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(KEY_SCREEN_OFF, true)

    fun choose(context: Context, screenOff: Boolean) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(KEY_SCREEN_OFF, screenOff).apply()
    }
}
