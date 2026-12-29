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
 * The time in which [profileId]'s usage may be reported, from when the profile shares it until it no longer does or
 * somebody else is signed in. It began at [since]. What the profile came across is kept here, and so forgotten with it.
 */
class UsageSession internal constructor(val profileId: String, val since: TimeMark) {
    // Replaced, never changed: the player reads them on its own thread.
    @Volatile internal var picked: Pair<UsageOrigin, TimeMark>? = null

    @Volatile internal var searched: String? = null

    @Volatile internal var origins = emptyMap<String, UsageOrigin>()

    @Volatile internal var opening = emptySet<String>()

    @Volatile internal var names = emptyMap<String, String>()

    @Volatile internal var screen: UsageScreen? = null

    /** [name] happened once. */
    fun happened(name: String, attributes: Map<String, Any> = emptyMap()) =
        Usage.report(this, name, 1.0, "none", attributes)

    /** [name] took [duration]. */
    fun lasted(name: String, duration: Duration, attributes: Map<String, Any>) =
        Usage.report(this, name, duration.toDouble(DurationUnit.SECONDS), "second", attributes)
}

/**
 * Reports what a profile watches, looks for and uses, as metrics named `usage.…` (docs/telemetry.md lists them). It
 * does only where the server collects that ([offered]) and as long as the profile hasn't turned it off ([session]);
 * until both are known, and while nobody is signed in, nothing is kept or sent.
 *
 * What takes time is reported in pieces ([lasting]), so an app the system ends loses only the last one. Their sum is
 * the time it took, and the piece that is `first` counts it once. Call it from the UI's thread.
 */
object Usage {
    private val offeredState = MutableStateFlow(false)

    /** Whether the server collects usage data from this app, so there is something to turn off. */
    val offered: StateFlow<Boolean> = offeredState.asStateFlow()

    private val sessionState = MutableStateFlow<UsageSession?>(null)

    /** What may be reported now, and as whose; null while nothing may. */
    val session: StateFlow<UsageSession?> = sessionState.asStateFlow()

    private val shown = MutableStateFlow(false)
    private val players = MutableStateFlow(0)

    /** What all usage is timed with. Tests bring their own. */
    var clock: TimeSource = TimeSource.Monotonic

    /** What each report says of the app and the device it runs on. */
    @Volatile private var device: Map<String, Any> = emptyMap()

    @Volatile private var language: String? = null

    @Volatile private var place = ""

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
    fun happened(name: String, attributes: Map<String, Any> = emptyMap()) {
        session.value?.happened(name, attributes)
    }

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
        session.value?.picked = UsageOrigin(place, row, query) to clock.markNow()
    }

    /** [titleId] is about to open or play from what was [picked], or else from somewhere on the open page. */
    fun found(titleId: String) {
        val session = session.value ?: return
        val origin = session.picked?.takeIf { (_, at) -> at.elapsedNow() < PICK }?.first ?: UsageOrigin(place)
        session.origins += titleId to origin
        session.picked = null
    }

    /** The page of [titleId] opens; it says what it shows with [opened]. */
    fun opening(titleId: String) {
        val session = session.value ?: return
        found(titleId)
        session.opening += titleId
    }

    /** The page of [titleId] shows [name]. Counts once per [opening], not when the user comes back to the page. */
    fun opened(titleId: String, name: String) {
        val session = session.value ?: return
        session.names += titleId to name
        if (titleId !in session.opening) return
        session.opening -= titleId
        val attributes = mapOf("title.id" to titleId, "title.name" to name) + originOf(titleId)
        session.happened("usage.title_opened", attributes)
    }

    /** Where the user came across [titleId], for what they do with it. */
    fun originOf(titleId: String?): Map<String, Any> {
        val origin = session.value?.origins?.get(titleId) ?: return emptyMap()
        return buildMap {
            put("from", origin.place)
            origin.row?.let { put("from.row", it) }
            origin.query?.let { put("from.query", it.take(MAX_TEXT)) }
        }
    }

    /** A search for [query] found [results] titles; the same one again counts once. */
    fun searched(query: String, results: Int) {
        val session = session.value ?: return
        if (query.isBlank() || query == session.searched) return
        session.searched = query
        val attributes = mapOf("query" to query.take(MAX_TEXT), "results" to results, "found" to (results > 0))
        session.happened("usage.search", attributes)
    }

    /** Reports how long each [current] page is open, while the app is in sight and no player is over it. */
    suspend fun screens(current: Flow<UsageScreen>) {
        combine(current, shown, players, session) { screen, visible, open, session ->
            screen to session.takeIf { visible && open == 0 }
        }
            .distinctUntilChanged()
            .collectLatest { (screen, session) ->
                place = screen.name
                if (session == null) return@collectLatest
                val previous = session.screen?.takeIf { it != screen }?.name
                session.screen = screen
                session.lasting("usage.screen") {
                    buildMap {
                        put("screen", screen.name)
                        previous?.let { put("previous", it) }
                        screen.row?.let { put("row", it) }
                        screen.titleId?.let { id ->
                            put("title.id", id)
                            session.names[id]?.let { put("title.name", it) }
                        }
                    }
                }
            }
    }

    /** Has [profileId]'s usage reported for as long as it runs, while the profile [shares] it. */
    internal suspend fun follow(profileId: String, shares: Flow<Boolean>) {
        offeredState.value = true
        try {
            shares.distinctUntilChanged().collectLatest { on ->
                if (!on) return@collectLatest
                val session = UsageSession(profileId, clock.markNow())
                sessionState.value = session
                try {
                    shown.collectLatest { visible -> if (visible) session.lasting("usage.session") { emptyMap() } }
                } finally {
                    sessionState.value = null
                }
            }
        } finally {
            offeredState.value = false
        }
    }

    /** Reports how long this runs, until it is cancelled. */
    private suspend fun UsageSession.lasting(name: String, attributes: () -> Map<String, Any>) {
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

    /** Reports what belongs to [of], unless that is over. */
    internal fun report(of: UsageSession, name: String, value: Double, unit: String, attributes: Map<String, Any>) {
        if (of !== session.value) return
        val app = language?.let { device + ("app.language" to it) } ?: device
        Telemetry.distribution(name, value, unit, app + attributes)
    }

    /** At most this much of what takes long is lost when the system ends the app. */
    val PIECE: Duration = 5.minutes

    /** How long a title that isn't in the library yet may take to open after its card was picked. */
    private val PICK = 15.seconds
    private const val MAX_TEXT = 200
}
