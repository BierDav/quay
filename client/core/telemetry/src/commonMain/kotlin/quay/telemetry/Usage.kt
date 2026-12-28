package quay.telemetry

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Where someone came across a title: a [row] of a page ([place]), or what they searched for ([query]). */
data class UsageOrigin(val place: String, val row: String? = null, val query: String? = null)

/** A page as it is reported: the title it is about, or the list it shows ([row]). */
data class UsageScreen(val name: String, val titleId: String? = null, val row: String? = null)

/**
 * Reports what a profile watches, looks for and uses, as metrics named `usage.…` (docs/telemetry.md lists them). It
 * does only where the server collects that ([offered]) and as long as the profile hasn't turned it off; until both are
 * known, and while nobody is signed in, nothing is kept or sent.
 *
 * What takes time is reported in pieces ([lasting]), so an app the system ends loses only the last one. Their sum is
 * the time it took, and the piece that is `first` counts it once. Call it from the UI's thread.
 */
object Usage {
    private val offeredState = MutableStateFlow(false)

    /** Whether the server collects usage data from this app, so there is something to turn off. */
    val offered: StateFlow<Boolean> = offeredState.asStateFlow()

    private val allowed = MutableStateFlow(false)
    private val shown = MutableStateFlow(false)
    private val players = MutableStateFlow(0)

    /** Tests bring their own. */
    internal var clock: TimeSource = TimeSource.Monotonic

    /** What each report says of the app and the device it runs on. */
    @Volatile private var device: Map<String, Any> = emptyMap()

    @Volatile private var language: String? = null

    @Volatile private var place = ""

    @Volatile private var picked: Pair<UsageOrigin, TimeMark>? = null

    @Volatile private var searched: String? = null

    // Replaced, never changed: a profile that signs out has them forgotten on another thread.
    @Volatile private var origins = emptyMap<String, UsageOrigin>()

    @Volatile private var opening = emptySet<String>()

    @Volatile private var names = emptyMap<String, String>()

    /** Says once, as the app starts, what it runs on; [platform] tells a phone's app from a TV's. */
    fun runsOn(platform: String, attributes: Map<String, String?> = emptyMap()) {
        device = buildMap {
            put("platform", platform)
            attributes.forEach { (key, value) -> if (!value.isNullOrBlank()) put(key, value) }
        }
    }

    fun speaks(language: String) {
        this.language = language
    }

    /** Whether the app is in sight; time counts only while it is. */
    fun appShown(visible: Boolean) {
        shown.value = visible
    }

    /** A player opened, or closed. While one is open, its viewing counts and the page under it does not. */
    fun playerOpen(open: Boolean) = players.update { (it + if (open) 1 else -1).coerceAtLeast(0) }

    /** [name] happened once. */
    fun happened(name: String, attributes: Map<String, Any> = emptyMap()) = report(name, 1.0, "none", attributes)

    /** [name] took [duration]. */
    fun lasted(name: String, duration: Duration, attributes: Map<String, Any>) =
        report(name, duration.toDouble(DurationUnit.SECONDS), "second", attributes)

    /** Someone used [feature]; [detail] says how. */
    fun feature(feature: String, detail: String? = null) = happened(
        "usage.feature",
        buildMap {
            put("feature", feature)
            detail?.let { put("detail", it) }
        },
    )

    /** Someone picked a title in [row] of the open page, which [opening] or [found] says next. */
    fun picked(row: String, query: String? = null) {
        picked = UsageOrigin(place, row, query) to clock.markNow()
    }

    /** [titleId] is about to open or play from what was [picked], or else from somewhere on the open page. */
    fun found(titleId: String) {
        val origin = picked?.takeIf { (_, at) -> at.elapsedNow() < PICK }?.first ?: UsageOrigin(place)
        origins = origins + (titleId to origin)
        picked = null
    }

    /** The page of [titleId] opens; it says what it shows with [opened]. */
    fun opening(titleId: String) {
        found(titleId)
        opening = opening + titleId
    }

    /** The page of [titleId] shows [name]. Counts once per [opening], not when the user comes back to the page. */
    fun opened(titleId: String, name: String) {
        names = names + (titleId to name)
        if (titleId !in opening) return
        opening = opening - titleId
        happened("usage.title_opened", mapOf("title.id" to titleId, "title.name" to name) + originOf(titleId))
    }

    /** Where the user came across [titleId], for what they do with it. */
    fun originOf(titleId: String?): Map<String, Any> {
        val origin = origins[titleId] ?: return emptyMap()
        return buildMap {
            put("from", origin.place)
            origin.row?.let { put("from.row", it) }
            origin.query?.let { put("from.query", it.take(MAX_TEXT)) }
        }
    }

    /** A search for [query] found [results] titles; the same one again, such as on coming back to it, counts once. */
    fun searched(query: String, results: Int) {
        if (query.isBlank() || query == searched) return
        searched = query
        happened("usage.search", mapOf("query" to query.take(MAX_TEXT), "results" to results, "found" to (results > 0)))
    }

    /** Reports how long each [current] page is open, while the app is in sight and no player is over it. */
    suspend fun screens(current: Flow<UsageScreen>) {
        var last: UsageScreen? = null
        combine(current, shown, players, allowed) { screen, visible, open, on ->
            screen to (visible && open == 0 && on)
        }
            .distinctUntilChanged()
            .collectLatest { (screen, counts) ->
                place = screen.name
                if (!counts) return@collectLatest
                val previous = last?.takeIf { it != screen }?.name
                last = screen
                lasting("usage.screen") {
                    buildMap {
                        put("screen", screen.name)
                        previous?.let { put("previous", it) }
                        screen.row?.let { put("row", it) }
                        screen.titleId?.let { id ->
                            put("title.id", id)
                            names[id]?.let { put("title.name", it) }
                        }
                    }
                }
            }
    }

    /**
     * Reports the signed-in profile's usage for as long as it runs, where the server collects it ([offered]) and
     * while the profile [shares] it.
     */
    internal suspend fun follow(shares: Flow<Boolean>, offered: Boolean) {
        if (!offered) return
        offeredState.value = true
        try {
            combine(shares, shown) { on, visible -> on to visible }.distinctUntilChanged()
                .collectLatest { (on, visible) ->
                    allowed.value = on
                    if (on && visible) lasting("usage.session") { emptyMap() }
                }
        } finally {
            allowed.value = false
            offeredState.value = false
            // The next profile's titles were found by someone else.
            forget()
        }
    }

    private fun forget() {
        picked = null
        searched = null
        origins = emptyMap()
        opening = emptySet()
        names = emptyMap()
    }

    /** Reports how long this runs, until it is cancelled. */
    private suspend fun lasting(name: String, attributes: () -> Map<String, Any>) {
        var since = clock.markNow()
        var first = true
        fun piece() {
            lasted(name, since.elapsedNow(), attributes() + ("first" to first))
            first = false
            since = clock.markNow()
        }
        try {
            while (true) {
                delay(PIECE)
                piece()
            }
        } finally {
            piece()
        }
    }

    private fun report(name: String, value: Double, unit: String, attributes: Map<String, Any>) {
        if (!allowed.value) return
        val app = language?.let { device + ("app.language" to it) } ?: device
        Telemetry.distribution(name, value, unit, app + attributes)
    }

    /** At most this much of what takes long is lost when the system ends the app. */
    val PIECE: Duration = 5.minutes

    /** How long a title that isn't in the library yet may take to open after its card was picked. */
    private val PICK = 15.seconds
    private const val MAX_TEXT = 200
}
