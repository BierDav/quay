package quay.ui.shared.restore

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import quay.ui.shared.navigation.QuayRoute

/** Bumped whenever [SavedUi] changes shape: state another version wrote is ignored rather than misread. */
internal const val SAVED_UI_VERSION = 1

/**
 * How long after quitting a video that was playing plays on by itself when the app opens again, as when the fleet
 * quits the app to update it and opens it again at once. Later, or paused, it opens paused where it was.
 */
const val AUTOPLAY_WINDOW_MS = 60_000L

/** Where the app stood for one profile when it last saved: its pages, bottom first, and the player if open. */
@Serializable
data class SavedUi(
    val version: Int,
    /** When it was saved, by the wall clock, in milliseconds since the epoch. */
    val savedAtMs: Long,
    val pages: List<SavedPage>,
    val player: SavedPlayer? = null,
    /**
     * When the app went down, written only on the way down (the Mac's shutdown hook, Android's last activity
     * stopping, the browser hiding the page); null when it was saved while the app ran, such as before a crash.
     */
    val exitedAtMs: Long? = null,
)

/** One page of the stack and what of it comes back: where it was scrolled to, the season picked, the search typed. */
@Serializable
data class SavedPage(
    val route: QuayRoute,
    /** The first visible item of a list, or the pixels scrolled on a page that scrolls as a whole. */
    val scrollIndex: Int = 0,
    val scrollOffset: Int = 0,
    /** The key of the list's first visible item, which finds it again where rows load or move in above it. */
    val scrollKey: String? = null,
    /** The item that had focus, on a TV, where focus rather than a drag moves the page. */
    val focus: String? = null,
    val season: Long? = null,
    val query: String? = null,
)

/** The video the player had open, where it stood, and whether it was playing. */
@Serializable
data class SavedPlayer(
    val titleId: String,
    val episodeId: String? = null,
    val videoId: String,
    val title: String,
    val subtitle: String? = null,
    val positionMs: Long,
    val playing: Boolean,
)

/**
 * Whether the player opens playing: it was playing when the app went down, at most [AUTOPLAY_WINDOW_MS] before
 * [nowMs]. Without a record of going down (a crash, or a kill before it could save) it opens paused, and a clock
 * that went back since counts as long ago.
 */
fun SavedUi.resumesPlaying(nowMs: Long): Boolean {
    val player = player ?: return false
    val exited = exitedAtMs ?: return false
    return player.playing && nowMs - exited in 0..AUTOPLAY_WINDOW_MS
}

/** Reads and writes [SavedUi] as JSON. Anything it cannot read, or another version wrote, reads as nothing. */
object SavedUiCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun encode(ui: SavedUi): String = json.encodeToString(SavedUi.serializer(), ui)

    @Suppress("TooGenericExceptionCaught") // Whatever the stored text is, a bad one must never stop the app starting.
    fun decode(text: String?): SavedUi? {
        if (text.isNullOrBlank()) return null
        val ui = try {
            json.decodeFromString(SavedUi.serializer(), text)
        } catch (_: Exception) {
            return null
        }
        return ui.takeIf { it.version == SAVED_UI_VERSION }
    }
}
