// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.feature.home

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import io.motohub.android.i18n.motoHubText
import io.motohub.android.ui.components.MotoHubDialogBody

/**
 * Asked when the rider starts mirroring and Shizuku runs: the phone's screen on, as always, or off, with
 * Shizuku copying it to the dash. The answer is kept for starts with nobody to ask.
 */
@Composable
fun MirrorScreenChoiceDialog(onChoose: (screenOff: Boolean) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(motoHubText("Phone screen during mirroring")) },
        text = {
            MotoHubDialogBody {
                Text(
                    motoHubText(
                        "Screen off: the dashboard shows the phone's screen while the phone stays dark. " +
                            "The power key lights it. Lock the phone and the dashboard waits until you unlock it."
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    motoHubText("Screen on: as always, Android asks to share the screen."),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        },
        confirmButton = {
            Button(onClick = { onChoose(true) }) { Text(motoHubText("Screen off")) }
        },
        dismissButton = {
            OutlinedButton(onClick = { onChoose(false) }) { Text(motoHubText("Screen on")) }
        }
    )
}
