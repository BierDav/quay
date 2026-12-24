package quay.ui.shared.connect

import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import quay.api.generated.models.ConnectCastReceiver
import quay.api.generated.models.ConnectDevice
import quay.api.generated.models.ConnectPlayback
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** What a [WatchPlace] is, for whoever names one ("on the television"). */
@Serializable
enum class WatchPlaceKind { PHONE, TV, COMPUTER, BROWSER, AIRPLAY, CHROMECAST }

/** What people call a device of this kind, in English and German. */
private val WatchPlaceKind.words: Set<String>
    get() = when (this) {
        WatchPlaceKind.PHONE -> PHONE_WORDS + TABLET_WORDS
        WatchPlaceKind.TV -> TV_WORDS
        WatchPlaceKind.COMPUTER -> setOf("computer", "mac", "macbook", "desktop", "laptop", "rechner")
        WatchPlaceKind.BROWSER -> setOf("browser", "web", "computer")
        WatchPlaceKind.AIRPLAY -> TV_WORDS + setOf("apple", "airplay")
        WatchPlaceKind.CHROMECAST -> TV_WORDS + setOf("chromecast", "cast", "google")
    }

private val PHONE_WORDS = setOf("phone", "smartphone", "handy", "telefon")
private val TABLET_WORDS = setOf("tablet")
private val TV_WORDS = setOf("tv", "television", "telly", "fernseher", "fernsehgerät")
private val KIND_WORDS = WatchPlaceKind.entries.flatMap { it.words }.toSet()

/**
 * Somewhere the profile can watch besides this device: another of its Quay devices, or a TV one of them casts to
 * ([receiverId], reached [through] that device). [device] is the one that takes the commands, as the server lists it
 * now; null for a place seen before that isn't online ([KnownWatchPlaces]).
 */
data class WatchPlace(
    val id: String,
    val name: String,
    val kind: WatchPlaceKind,
    val through: String? = null,
    val device: ConnectDevice? = null,
    val receiverId: String? = null,
) {
    /** Whether it could start playing now, as far as the server knows. */
    val reachable: Boolean get() = device?.canPlay == true

    /** What it plays or has paused: what a computer casts shows on the television, not on itself. */
    val playback: ConnectPlayback? get() = device?.takeIf { it.casting == receiverId }?.playback
}

/** The places [devices] offer the device [self], each once: those devices, then the TVs they cast to. */
fun watchPlaces(self: String, devices: List<ConnectDevice>): List<WatchPlace> =
    devices.filter { it.id != self }.map { device ->
        WatchPlace(device.id, device.name, device.kind.place(), device = device)
    } + castThrough(self, devices, own = emptyList()).map { through ->
        WatchPlace(
            id = through.receiver.id,
            name = through.receiver.name,
            kind = through.receiver.kind.place(),
            through = through.device.name,
            device = through.device,
            receiverId = through.receiver.id,
        )
    }

private fun ConnectDevice.Kind.place() = when (this) {
    ConnectDevice.Kind.DESKTOP -> WatchPlaceKind.COMPUTER
    ConnectDevice.Kind.WEB -> WatchPlaceKind.BROWSER
    ConnectDevice.Kind.PHONE -> WatchPlaceKind.PHONE
    ConnectDevice.Kind.TV -> WatchPlaceKind.TV
}

private fun ConnectCastReceiver.Kind.place() = when (this) {
    ConnectCastReceiver.Kind.AIRPLAY -> WatchPlaceKind.AIRPLAY
    ConnectCastReceiver.Kind.CHROMECAST -> WatchPlaceKind.CHROMECAST
}

/**
 * Whether [text] means the device in hand, called [name], which is a [tablet] or a phone. "Phone" on a tablet means
 * another device, and so does the name of one of the [others]; "this phone" means the one in hand, whatever it is.
 */
fun meansThisDevice(text: String, name: String, tablet: Boolean, others: List<String>): Boolean {
    val exact = text.plainWords()
    val words = text.words()
    val own = when {
        words.any { it in POINTING } -> PHONE_WORDS + TABLET_WORDS
        tablet -> TABLET_WORDS
        else -> PHONE_WORDS
    }
    val pointsHere = words.isNotEmpty() && (POINTING + "device" + own).containsAll(words)
    return exact == name.plainWords() || (pointsHere && others.none { it.plainWords() == exact })
}

/**
 * The places [text] can mean, an ID or a name as someone says it. A name that fits exactly goes before one that has
 * all its words, which goes before the kind of device ("the television", "Apple TV"). A kind alone ("TV") means every
 * device of that kind, not the one that has the word in its name. Of several, those that can be reached now are meant.
 */
fun List<WatchPlace>.called(text: String): List<WatchPlace> {
    val exact = text.plainWords()
    val words = text.words()
    val fits = listOf<(WatchPlace) -> Boolean>(
        { it.id == text.trim() },
        { it.name.plainWords() == exact },
        { !KIND_WORDS.containsAll(words) && it.name.plainWords().containsAll(words) },
        { words.isNotEmpty() && (it.name.plainWords() + it.kind.words).containsAll(words) },
    ).firstNotNullOfOrNull { fit -> filter(fit).ifEmpty { null } }.orEmpty()
    return fits.filter { it.reachable }.ifEmpty { fits }
}

/**
 * Whether [text] is this place's full name and tells it from any other, as a kind of device ("TV") doesn't, nor the
 * name of a browser ("Chrome on Mac").
 */
internal fun WatchPlace.isNamed(text: String): Boolean {
    val words = text.words()
    return kind != WatchPlaceKind.BROWSER && name.words() == words && !KIND_WORDS.containsAll(words)
}

/** The words of a device's or profile's name, in lower case, an apostrophe being no gap: "davids mac". */
internal fun String.plainWords(): List<String> = lowercase().filterNot { it == '\'' || it == '’' }
    .map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("").split(' ').filter { it.isNotEmpty() }

/** [plainWords] without those that only lead up to the name ("on my"). */
internal fun String.words(): List<String> = plainWords().filterNot { it in FILLERS }

private val FILLERS = setOf(
    "the", "my", "our", "a", "on", "in", "at", "auf", "im", "am", "der", "die", "das", "dem", "den", "mein", "meinem",
    "meinen", "meiner", "unser", "unserem",
)

private val POINTING = setOf("this", "here", "hier", "diesem", "dieses")

/** A place seen before, kept so it can be told from one that doesn't exist while it is offline. */
@Serializable
data class KnownWatchPlace(
    val id: String,
    val name: String,
    val kind: WatchPlaceKind,
    val through: String? = null,
    val seenAt: Instant,
)

/** The places a profile's devices offered lately, whether or not they are online. */
@Serializable
data class KnownWatchPlaces(val places: List<KnownWatchPlace> = emptyList()) {
    /**
     * With [online], seen [now], and without what hasn't been seen for long. It keeps the day alone, so that seeing the
     * same devices again changes nothing.
     */
    fun seen(online: List<WatchPlace>, now: Instant = Clock.System.now()): KnownWatchPlaces {
        val today = Instant.fromEpochSeconds(now.epochSeconds / DAY_SECONDS * DAY_SECONDS)
        val current = online.map { KnownWatchPlace(it.id, it.name, it.kind, it.through, today) }
        val others = places.filter { known -> online.none(known::isNow) && today - known.seenAt < FORGET_AFTER }
        return KnownWatchPlaces((current + others).take(MAX_KNOWN))
    }

    /** [online] and, after them, the known places that are not. */
    fun with(online: List<WatchPlace>): List<WatchPlace> = online + places.filter { online.none(it::isNow) }
        .map { WatchPlace(it.id, it.name, it.kind, it.through) }

    fun encode(): String = Json.encodeToString(serializer(), this)

    companion object {
        private val FORGET_AFTER = 90.days
        private const val DAY_SECONDS = 86_400L
        private const val MAX_KNOWN = 32

        /** What [encode] gave, or nothing known if it can't be read. */
        fun decode(text: String?): KnownWatchPlaces =
            text?.let { runCatching { Json.decodeFromString(serializer(), it) }.getOrNull() } ?: KnownWatchPlaces()
    }
}

/** Whether [place] is this one: the same, or one of the same name and kind, as after Quay was installed again. */
private fun KnownWatchPlace.isNow(place: WatchPlace): Boolean =
    place.id == id || (place.kind == kind && place.name == name)

/** How far a place got with what it was asked to play. */
enum class RemoteStart {
    /** It reports that the video plays. */
    PLAYING,

    /** It took the request but hasn't said that it plays. */
    ASKED,

    /** The TV shows a code that has to be entered first; Quay on this device asks for it. */
    CODE_NEEDED,

    /** It went offline. */
    GONE,
}

/**
 * Waits up to [timeout] for [place] to play [videoId], which it was just asked to: [place] holds the device as it was
 * listed before. Taking the command is not playing: only the device's own report counts.
 */
suspend fun QuayConnect.awaitStart(place: WatchPlace, videoId: String, timeout: Duration): RemoteStart {
    val before = place.device ?: return RemoteStart.GONE
    return withTimeoutOrNull(timeout) {
        combine(online, devices) { online, devices -> devices.takeIf { online && it.isNotEmpty() } }
            .mapNotNull { devices -> devices?.let { started(it, before, place.receiverId, videoId) } }
            .first()
    } ?: RemoteStart.ASKED
}

private fun QuayConnect.started(
    devices: List<ConnectDevice>,
    before: ConnectDevice,
    receiverId: String?,
    videoId: String,
): RemoteStart? {
    val device = devices.firstOrNull { it.id == before.id } ?: return RemoteStart.GONE
    val asksCode = device.pairing?.let { it.receiverId == receiverId && it.`for` == identity.id } == true
    val playback = device.playback
    return when {
        asksCode -> RemoteStart.CODE_NEEDED

        // A report from before the request says nothing of it.
        device.updatedAt == before.updatedAt || playback == null -> null

        playback.videoId == videoId && !playback.paused && (receiverId == null || device.casting == receiverId) ->
            RemoteStart.PLAYING

        else -> null
    }
}

/** Waits up to [timeout] for the device [id] to report playback that is [done]; what it reports then, or last. */
suspend fun QuayConnect.awaitReport(
    id: String,
    timeout: Duration,
    done: (ConnectPlayback?) -> Boolean,
): ConnectPlayback? {
    fun reported(devices: List<ConnectDevice>) = devices.firstOrNull { it.id == id }?.playback
    withTimeoutOrNull(timeout) { devices.first { done(reported(it)) } }
    return reported(devices.value)
}

/** Where [device]'s picture shows: on the TV it casts to, if any, else on itself. */
fun ConnectDevice.shownOn(): String = receivers.orEmpty().firstOrNull { it.id == casting }?.name ?: name
