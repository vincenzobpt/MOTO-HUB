// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.shizuku;

import android.view.Surface;

// The privileged half of ScreenOffMirror, served from Shizuku's shell-uid process. Explicit
// transaction numbers because Shizuku reserves 16777114 for destroy().
interface IScreenOffMirror {
    void destroy() = 16777114;

    // A copy of the phone's own screen drawing into [surface]; the phone is held awake with its panel
    // off while it exists. True when the system made it. One at a time: a second call replaces the first.
    boolean start(in Surface surface, int width, int height, int dpi) = 1;

    // Releases the copy; the phone it held dark goes back to sleep.
    void stop() = 2;
}
