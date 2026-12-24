package quay.ui.shared.assistant

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import quay.ui.shared.connect.WatchPlace
import quay.ui.shared.connect.WatchPlaceKind
import quay.ui.shared.connect.called
import quay.ui.shared.connect.isNamed
import quay.ui.shared.connect.plainWords
import quay.ui.shared.connect.words
import quay.ui.shared.screens.ProfileChoice

/** Which of the profiles signed in here an assistant's request is for; see [askedFor]. */
sealed interface AskedProfile {
    data class One(val profile: ProfileChoice) : AskedProfile

    /** No profile is called that. */
    data object NoSuchProfile : AskedProfile

    /** Several profiles are called that; the caller has to say which. */
    data class SeveralProfiles(val profiles: List<ProfileChoice>) : AskedProfile

    /** The device is one of several profiles, none of which the request would be for without it. */
    data class SeveralOwners(val profiles: List<ProfileChoice>) : AskedProfile

    /** No profile has a device called that; [places] are those they have. */
    data class NoSuchDevice(val places: List<WatchPlace>) : AskedProfile

    /** Several profiles are signed in, and none is open or the default. */
    data object NotChosen : AskedProfile
}

/** The [places] a profile can reach now and those it could before; its server did not say if not [asOfNow]. */
data class ProfilePlaces(val places: List<WatchPlace>, val asOfNow: Boolean = true)

/**
 * Whom a request is for that names the profile [name], the [device] to play on, both or neither. A profile that is
 * named counts. Otherwise it is the [open] one, by its ID, else the default, else the only one signed in. If that one
 * doesn't have the [device] named, but one other profile does, the request is for that one.
 *
 * The other profiles are only asked for theirs ([placesOf]) if it takes them to tell.
 */
suspend fun List<ProfileChoice>.askedFor(
    name: String?,
    device: String?,
    open: String?,
    placesOf: suspend (ProfileChoice) -> ProfilePlaces,
): AskedProfile {
    if (name != null) return named(name)
    val usual = firstOrNull { it.id == open } ?: firstOrNull { it.default } ?: singleOrNull()
    if (device != null && size > 1) return ownerOf(device, usual, placesOf)
    return usual?.let(AskedProfile::One) ?: AskedProfile.NotChosen
}

/**
 * Whose [device] is meant: the [usual] profile's if it knows one called that, even if it can't reach it, unless that
 * same device now belongs to another, or another's has that very name; else that of the one that has it. While the
 * usual profile's server doesn't say what it has, it stays with that profile.
 */
private suspend fun List<ProfileChoice>.ownerOf(
    device: String,
    usual: ProfileChoice?,
    placesOf: suspend (ProfileChoice) -> ProfilePlaces,
): AskedProfile {
    val known = usual?.let { placesOf(it) }
    val own = known?.places.orEmpty().called(device)
    if (usual != null && (known?.asOfNow == false || own.any { it.reachable })) return AskedProfile.One(usual)
    val others = coroutineScope {
        (this@ownerOf - setOfNotNull(usual)).map { async { it to placesOf(it).places } }.awaitAll()
    }
    val there = others.flatMap { (_, places) -> places }
    val meant = if (own.isEmpty()) {
        there.called(device)
    } else {
        there.filter { it.reachable && (it.isOneOf(own) || it.isNamed(device)) }
    }
    val owners = others.filter { (_, places) -> places.any { it in meant } }.map { (profile, _) -> profile }
    return when {
        owners.size > 1 -> AskedProfile.SeveralOwners(owners)
        owners.size == 1 -> AskedProfile.One(owners.single())
        usual != null && own.isNotEmpty() -> AskedProfile.One(usual)
        else -> AskedProfile.NoSuchDevice(known?.places.orEmpty() + there)
    }
}

/** Whether this is one of [places], perhaps with Quay installed again since. Everyone's browser has the same name. */
private fun WatchPlace.isOneOf(places: List<WatchPlace>) =
    places.any { it.id == id || (kind != WatchPlaceKind.BROWSER && it.kind == kind && it.name == name) }

/** The profile called [text]; a name that fits exactly goes before one that has all its words ("Bea's profile"). */
private fun List<ProfileChoice>.named(text: String): AskedProfile {
    val exact = text.plainWords()
    val words = text.words().filterNot { it in PROFILE_WORDS }
    val fits = listOf<(List<String>) -> Boolean>(
        { it == exact },
        { words.isNotEmpty() && it.containsAll(words) },
        { name -> words.isNotEmpty() && name.map(::unpossessive).containsAll(words.map(::unpossessive)) },
    ).firstNotNullOfOrNull { fit -> filter { fit(it.name.plainWords()) }.ifEmpty { null } }.orEmpty()
    return when (fits.size) {
        0 -> AskedProfile.NoSuchProfile
        1 -> AskedProfile.One(fits.single())
        else -> AskedProfile.SeveralProfiles(fits)
    }
}

/** "Beas" is Bea's. */
private fun unpossessive(word: String) = word.removeSuffix("s")

private val PROFILE_WORDS = setOf("profile", "profil", "account", "konto")

/**
 * These profiles as an assistant can tell them apart by name alone: each once, even if it is signed in at two
 * addresses, and those of the same name numbered.
 */
fun List<ProfileChoice>.nameable(): List<ProfileChoice> {
    val once = distinctBy { it.id }.map { profile ->
        profile.copy(default = any { it.id == profile.id && it.default })
    }
    return once.map { profile ->
        val same = once.filter { it.name.plainWords() == profile.name.plainWords() }
        if (same.size == 1) profile else profile.copy(name = "${profile.name} (${same.indexOf(profile) + 1})")
    }
}

/** A place, and the [profiles] that can play there now or, if none can, those that could before. */
data class SharedPlace(val place: WatchPlace, val profiles: List<ProfileChoice>)

/** The places of all profiles, one that several share once; those that can be reached now go first. */
fun Map<ProfileChoice, List<WatchPlace>>.shared(): List<SharedPlace> =
    flatMap { (profile, places) -> places.map { it to profile } }.groupBy { (place, _) -> place.id }.values
        .map { all ->
            val now = all.filter { (place, _) -> place.reachable }.ifEmpty { all }
            val shown = now.firstOrNull { (place, _) -> place.playback != null } ?: now.first()
            SharedPlace(shown.first, now.map { (_, profile) -> profile }.distinct())
        }
        .sortedByDescending { it.place.reachable }
