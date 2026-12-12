// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors.
// Part of MOTO-HUB. Free software under the GNU AGPL v3; see LICENSE.
package io.motohub.android.feature.diagnostics

import io.motohub.android.session.LogLevel
import io.motohub.android.session.ProjectionEvent

internal enum class LogLevelFilter {
    ALL,
    WARNINGS_AND_ERRORS,
    ERRORS_ONLY
}

internal data class LogLevelCounts(
    val total: Int,
    val warningsAndErrors: Int,
    val errors: Int
)

/**
 * Counts diagnostic entries per severity bucket so the log screen can display live totals
 * on its filter chips.
 */
internal fun countLogLevels(events: List<ProjectionEvent>): LogLevelCounts {
    var warningsAndErrors = 0
    var errors = 0
    for (event in events) {
        when (event.level) {
            LogLevel.WARNING -> warningsAndErrors++
            LogLevel.ERROR -> {
                warningsAndErrors++
                errors++
            }
            LogLevel.DEBUG, LogLevel.INFO -> Unit
        }
    }
    return LogLevelCounts(
        total = events.size,
        warningsAndErrors = warningsAndErrors,
        errors = errors
    )
}

/**
 * Filters diagnostic entries for on-screen scanning by severity and case-insensitive substring
 * match against either [ProjectionEvent.source] or [ProjectionEvent.message].
 *
 * Copy and Share continue exporting the full persistent log; filtering only narrows the list
 * rendered on screen so riders can immediately isolate warnings, errors, or a subsystem
 * (such as `WATCHDOG`, `ENCODER`, or `fps`) out of up to 1,500 lines.
 */
internal fun filterApplicationLogs(
    events: List<ProjectionEvent>,
    levelFilter: LogLevelFilter,
    query: String
): List<ProjectionEvent> {
    val needle = query.trim()
    return events.filter { event ->
        val levelMatches = when (levelFilter) {
            LogLevelFilter.ALL -> true
            LogLevelFilter.WARNINGS_AND_ERRORS ->
                event.level == LogLevel.WARNING || event.level == LogLevel.ERROR
            LogLevelFilter.ERRORS_ONLY -> event.level == LogLevel.ERROR
        }
        if (!levelMatches) return@filter false
        if (needle.isEmpty()) return@filter true
        event.source.contains(needle, ignoreCase = true) ||
            event.message.contains(needle, ignoreCase = true)
    }
}
