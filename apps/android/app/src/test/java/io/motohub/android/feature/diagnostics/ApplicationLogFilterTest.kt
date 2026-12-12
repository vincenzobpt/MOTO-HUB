// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.feature.diagnostics

import io.motohub.android.session.LogLevel
import io.motohub.android.session.ProjectionEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class ApplicationLogFilterTest {

    private val sampleEvents = listOf(
        ProjectionEvent(1_000L, "T-BOX", "Handshake probe detail", LogLevel.DEBUG, sequence = 1L),
        ProjectionEvent(2_000L, "ENCODER", "Frames sent to T-Box: 1800 (24.0 fps over 60s).", LogLevel.INFO, sequence = 2L),
        ProjectionEvent(3_000L, "WATCHDOG", "Mirroring recovery requested: Wi-Fi Direct lost.", LogLevel.WARNING, sequence = 3L),
        ProjectionEvent(4_000L, "MIRROR", "Mirroring recovery timed out after 120 seconds.", LogLevel.ERROR, sequence = 4L)
    )

    @Test
    fun `counts total, warnings-plus-errors, and errors accurately`() {
        val counts = countLogLevels(sampleEvents)

        assertEquals(LogLevelCounts(total = 4, warningsAndErrors = 2, errors = 1), counts)
    }

    @Test
    fun `filters by severity level`() {
        assertEquals(
            listOf(1L, 2L, 3L, 4L),
            filterApplicationLogs(sampleEvents, LogLevelFilter.ALL, "").map { it.sequence }
        )
        assertEquals(
            listOf(3L, 4L),
            filterApplicationLogs(sampleEvents, LogLevelFilter.WARNINGS_AND_ERRORS, "").map { it.sequence }
        )
        assertEquals(
            listOf(4L),
            filterApplicationLogs(sampleEvents, LogLevelFilter.ERRORS_ONLY, "").map { it.sequence }
        )
    }

    @Test
    fun `search matches source or message case-insensitively and ignores surrounding whitespace`() {
        assertEquals(
            listOf(2L),
            filterApplicationLogs(sampleEvents, LogLevelFilter.ALL, "  fps ").map { it.sequence }
        )
        assertEquals(
            listOf(3L),
            filterApplicationLogs(sampleEvents, LogLevelFilter.ALL, "watchdog").map { it.sequence }
        )
    }

    @Test
    fun `combines severity filter with text query`() {
        assertEquals(
            listOf(4L),
            filterApplicationLogs(sampleEvents, LogLevelFilter.ERRORS_ONLY, "recovery").map { it.sequence }
        )
        assertEquals(
            emptyList<Long>(),
            filterApplicationLogs(sampleEvents, LogLevelFilter.WARNINGS_AND_ERRORS, "encoder").map { it.sequence }
        )
    }
}
