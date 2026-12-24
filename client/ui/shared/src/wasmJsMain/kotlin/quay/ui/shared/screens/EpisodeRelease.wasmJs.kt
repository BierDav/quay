@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.ui.shared.screens

import kotlinx.datetime.LocalDate
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.js

internal actual fun formatEpisodeDate(date: LocalDate, tag: String): String = shortDate(date.toString(), tag)

internal actual fun formatFullDate(date: LocalDate, tag: String): String = fullDate(date.toString(), tag)

// ISO date strings parse at midnight UTC. Format in UTC so a western time zone cannot move the day back.
private fun shortDate(iso: String, tag: String): String = js(
    "new Intl.DateTimeFormat(tag, { month: 'short', day: 'numeric', timeZone: 'UTC' }).format(new Date(iso))",
)

private fun fullDate(iso: String, tag: String): String = js(
    """new Intl.DateTimeFormat(tag, { year: 'numeric', month: 'short', day: 'numeric', timeZone: 'UTC' })
        .format(new Date(iso))""",
)
