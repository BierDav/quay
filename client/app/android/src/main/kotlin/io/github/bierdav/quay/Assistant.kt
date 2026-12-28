package io.github.bierdav.quay

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import quay.api.generated.models.ConnectPlayback
import quay.api.generated.models.SendConnectCommandInputBody
import quay.data.model.EpisodeId
import quay.data.model.ShowEpisode
import quay.data.model.TitleId
import quay.data.sync.ProfileSyncStore
import quay.player.PlaybackStatus
import quay.telemetry.Usage
import quay.ui.i18n.LanguageMapping
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.assistant.AskedProfile
import quay.ui.shared.assistant.ProfilePlaces
import quay.ui.shared.assistant.TitleChoice
import quay.ui.shared.assistant.askedFor
import quay.ui.shared.assistant.chooseTitle
import quay.ui.shared.assistant.goOnAfter
import quay.ui.shared.assistant.nameable
import quay.ui.shared.assistant.searchLibrary
import quay.ui.shared.assistant.shared
import quay.ui.shared.assistant.watchedLater
import quay.ui.shared.connect.ConnectException
import quay.ui.shared.connect.PlayingNow
import quay.ui.shared.connect.QuayConnect
import quay.ui.shared.connect.RemotePlayback
import quay.ui.shared.connect.RemoteStart
import quay.ui.shared.connect.WatchPlace
import quay.ui.shared.connect.awaitOnline
import quay.ui.shared.connect.awaitReport
import quay.ui.shared.connect.awaitStart
import quay.ui.shared.connect.meansThisDevice
import quay.ui.shared.connect.playingNow
import quay.ui.shared.connect.shownOn
import quay.ui.shared.connect.toResume
import quay.ui.shared.connect.watchPlaces
import quay.ui.shared.screens.ProfileChoice
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Does what [QuayAppFunctions] offers assistants, with what the app itself uses: the offline search, the episode that
 * Watch now plays, the open player and Quay Connect.
 *
 * Quay is mostly in the background then, where Android lets it open no window. So a video for this phone comes back as
 * a [PendingIntent] for the assistant, which is in front, to launch. Another device needs no window here.
 *
 * A request is for one of the profiles signed in here ([askedProfile]). If that isn't the open one, it is lent for the
 * request ([asProfile]), and what the open one shows and plays here goes on.
 */
@RequiresApi(Build.VERSION_CODES.BAKLAVA)
@OptIn(UnstableApi::class)
internal class Assistant(private val app: QuayApplication) {
    private val language get() = LanguageMapping
        .resolve(app.languageSettings.selectedTag.value, Locale.getDefault().toLanguageTag()).contentLanguage

    /** Someone asked for [action]. Not reported for a [profile] they named: it may not be the open one. */
    private fun used(action: String, profile: String?) {
        if (profile == null) Usage.feature("assistant", action)
    }

    suspend fun search(query: String, profile: String?): LibrarySearchResult = answer(profile) { store ->
        val found = store.searchLibrary(query, store.catchUpTime())
        used("search", profile)
        if (found.isEmpty()) TitleChoice.NoSuchTitle.orThrow(query, language)
        LibrarySearchResult(found.map { it.asLibraryTitle(language) })
    }

    suspend fun play(
        title: String,
        season: Int?,
        episode: Int?,
        fromStart: Boolean,
        device: String?,
        profile: String?,
    ): PlaybackStart = start(profile, device) { store ->
        used("play", profile)
        // Named first: a device that isn't there says so before anything is looked up.
        val place = device?.let { placeCalled(it, store) }
        store.catchUp(store.catchUpTime())
        val choice = store.chooseTitle(title, season, episode, language).orThrow(title, language)
        val request = if (fromStart) choice.request.copy(startPositionSeconds = 0.0) else choice.request
        if (place == null) playHere(store, request) else playOn(place, store, request)
    }

    suspend fun goOn(device: String?, profile: String?): PlaybackStart = start(profile, device) { store ->
        used("continue", profile)
        val place = device?.let { placeCalled(it, store) }
        when (val current = currentOrNull(store)) {
            null -> goOnWithLast(store, place)

            is Current.Here -> when {
                current.finished -> goOnWithLast(store, place, current.playback.asRequest())
                place == null -> resumeHere(store, current.playback)
                else -> moveFromHere(place, store, current.playback)
            }

            is Current.There -> when {
                current.finished -> goOnWithLast(
                    store,
                    if (device == null) placeOf(current.playing, store) else place,
                    current.playing.asRequest(),
                )

                device == null -> resumeThere(store, current.playing)

                place == null -> playHere(store, current.playing.asRequest())

                else -> move(place, store, current.playing)
            }
        }
    }

    private suspend fun goOnWithLast(
        store: ProfileSyncStore,
        place: WatchPlace?,
        finished: PlaybackRequest? = null,
    ): PlaybackStart {
        store.catchUp(store.catchUpTime())
        val request = store.goOnAfter(finished, language)
            ?: throw AssistantError.NOTHING_TO_CONTINUE.because("Nothing was started that isn't finished.")
        return if (place == null) playHere(store, request) else playOn(place, store, request)
    }

    suspend fun devices(): PlaybackDevices = app.connect.whileAsked {
        val profiles = signedIn()
        val now = coroutineScope { profiles.map { async { it to app.connect.placesNow(it) } }.awaitAll() }.toMap()
        val phone = app.connect.identity()
        val self = PlaybackDevice(
            deviceId = phone.id,
            name = phone.name,
            kind = DEVICE_THIS_PHONE,
            profiles = profiles.map { it.name },
            reachable = true,
            nowPlaying = openStore()?.let(app.connect::player)?.title,
            whyUnreachable = null,
        )
        val others = now.mapValues { (profile, places) ->
            app.connect.known(profile.id).with(places.orEmpty())
        }.shared()
        PlaybackDevices(
            profiles = profiles.map { PlaybackProfile(it.name, isOpen = it.isOpen(), isDefault = it.default) },
            devices = listOf(self) + others.map { (place, whose) ->
                PlaybackDevice(
                    deviceId = place.id,
                    name = place.name,
                    kind = place.kind.asDeviceKind(),
                    profiles = whose.map { it.name },
                    reachable = place.reachable,
                    nowPlaying = place.playback?.title,
                    whyUnreachable = if (whose.all { now[it] == null }) OFFLINE else place.whyUnreachable(),
                )
            },
        )
    }

    suspend fun nowPlaying(device: String?, profile: String?): NowPlaying =
        answer(profile, device) { store -> current(store, device).now(store) }

    suspend fun pause(device: String?, profile: String?): NowPlaying = answer(profile, device) { store ->
        used("pause", profile)
        val current = current(store, device)
        when (current) {
            is Current.Here -> {
                current.playback.pause()
                current.playback.settled { !it.showsPause }
            }

            is Current.There -> current.command(store, SendConnectCommandInputBody.Action.PAUSE) { it?.paused != false }
        }
        current.latest(store, device).now(store)
    }

    suspend fun resume(device: String?, profile: String?): NowPlaying = answer(profile, device) { store ->
        used("resume", profile)
        val current = current(store, device, toResume = true)
        val plays = when (current) {
            is Current.Here -> current.playback.playOn()

            is Current.There -> {
                current.command(store, SendConnectCommandInputBody.Action.RESUME) { it?.paused != true }
                true
            }
        }
        val now = current.latest(store, device).now(store)
        if (plays) now else now.copy(state = STATE_READY_TO_OPEN)
    }

    suspend fun stop(device: String?, profile: String?): NowPlaying = answer(profile, device) { store ->
        used("stop", profile)
        val current = current(store, device)
        val before = current.now(store)
        val stopped = when (current) {
            is Current.Here -> closeHere(store)

            // Offline, this phone no longer hears what plays there, which is not a stop.
            is Current.There ->
                current.command(store, SendConnectCommandInputBody.Action.STOP) { it == null } == null &&
                    app.connect.connectOf(store).online.value
        }
        // A device that says nothing may still play: then its own last report is the answer.
        if (stopped) before.copy(state = STATE_STOPPED, openPlayer = null) else current.latest(store, device).now(store)
    }

    suspend fun seek(positionSeconds: Int?, offsetSeconds: Int?, device: String?, profile: String?): NowPlaying =
        answer(profile, device) { store ->
            if ((positionSeconds == null) == (offsetSeconds == null)) {
                throw AssistantError.INVALID_POSITION.because("Give either positionSeconds or offsetSeconds.")
            }
            val current = current(store, device)
            val now = current.now(store)
            val target = (positionSeconds ?: (now.positionSeconds + (offsetSeconds ?: 0)))
                .coerceIn(0, now.durationSeconds ?: Int.MAX_VALUE)
            when (current) {
                is Current.Here -> {
                    current.playback.seekTo(target * MILLIS)
                    // The player says where it stands once it has the video there.
                    current.now(store).copy(positionSeconds = target)
                }

                is Current.There -> {
                    current.command(store, SendConnectCommandInputBody.Action.SEEK, target.toDouble()) {
                        it == null || abs(it.positionSeconds - target) <= SEEK_SLACK_SECONDS
                    }
                    current.latest(store, device).now(store)
                }
            }
        }

    // What plays now, on this phone or elsewhere.

    private sealed interface Current {
        /** Whether it played to its end. */
        val finished: Boolean

        class Here(val playback: PhonePlayback, override val finished: Boolean) : Current

        class There(val playing: RemotePlayback, override val finished: Boolean) : Current
    }

    /**
     * What the profile plays or has paused now, on the [device] named or, without one, on any; or the error that says
     * why there is nothing to control.
     */
    private suspend fun current(store: ProfileSyncStore, device: String?, toResume: Boolean = false): Current {
        val place = device?.let { placeCalled(it, store) }
        val connect = app.connect.connectOf(store)
        val current = when {
            device == null -> currentOrNull(store, toResume)

            place == null -> app.connect.player(store)?.let { Current.Here(it, finished = false) }

            else -> (place.device ?: place.deviceOrThrow()).takeIf { place.playback != null }
                ?.let(connect::remoteOf)?.let { Current.There(it, finished = false) }
        }
        return current ?: throw when {
            device != null ->
                AssistantError.NOTHING_PLAYING
                    .because("Nothing plays or is paused on ${place?.name ?: "this phone"}.")

            connect.online.value ->
                AssistantError.NOTHING_PLAYING
                    .because("Nothing plays or is paused on any device." + othersThan(store))

            else ->
                AssistantError.SERVER_UNREACHABLE
                    .because("Nothing plays on this phone, and what other devices play is unknown: $OFFLINE")
        }
    }

    /** That only the profile of [store] was looked at, if there are others: what they play is not touched unasked. */
    private fun othersThan(store: ProfileSyncStore): String {
        val others = profiles().filter { it.id != store.profileId.value }.ifEmpty { return "" }
        return " This is about ${nameOf(store)}'s profile. For what another one plays, give that profile: " +
            "${others.joinToString { it.name }}."
    }

    private suspend fun currentOrNull(store: ProfileSyncStore, toResume: Boolean = false): Current? {
        val here = app.connect.player(store)
        // In view, Quay has been running and would have heard if another device had taken over.
        val inView = here != null && app.connect.playerInView()
        val wait = if (inView) Duration.ZERO else ONLINE_WAIT
        val now = app.connect.connectOf(store).playingNow(here?.status, inView, wait) { there ->
            store.catchUp(store.catchUpTime())
            here != null && store.watchedLater(here.asRequest(), there.asRequest())
        }
        return when (val current = if (toResume) now?.toResume(here?.status) else now) {
            is PlayingNow.Here -> here?.let { Current.Here(it, current.finished) }
            is PlayingNow.There -> Current.There(current.playing, current.finished)
            null -> null
        }
    }

    /** The same player after a command, or what the other device says by now. */
    private suspend fun Current.latest(store: ProfileSyncStore, device: String?): Current = when (this) {
        is Current.Here -> this

        is Current.There -> {
            val connect = app.connect.connectOf(store)
            connect.devices.value.firstOrNull { it.id == playing.device.id }?.let(connect::remoteOf)
                ?.let { Current.There(it, finished) } ?: current(store, device)
        }
    }

    private suspend fun Current.now(store: ProfileSyncStore): NowPlaying = when (this) {
        is Current.Here -> {
            val status = playback.status
            val episode = store.episode(playback.slot.titleId, playback.slot.episodeId)
            NowPlaying(
                state = status.asState(),
                titleId = playback.slot.titleId,
                title = playback.title,
                season = episode?.seasonNumber,
                episode = episode?.episodeNumber,
                positionSeconds = (status.positionMs / MILLIS).toInt(),
                durationSeconds = (status.durationMs / MILLIS).toInt().takeIf { it > 0 },
                device = hereName(store),
                profile = nameOf(store),
                onThisPhone = true,
                openPlayer = reopenPlayer(),
            )
        }

        is Current.There -> {
            val playback = playing.playback
            val episode = store.episode(playback.titleId, playback.episodeId)
            NowPlaying(
                state = if (playback.paused) STATE_PAUSED else STATE_PLAYING,
                titleId = playback.titleId,
                title = playback.title,
                season = episode?.seasonNumber,
                episode = episode?.episodeNumber,
                positionSeconds = playing.positionSeconds.toInt(),
                durationSeconds = playback.durationSeconds.toInt().takeIf { it > 0 },
                device = playing.device.shownOn(),
                profile = nameOf(store),
                onThisPhone = false,
                openPlayer = null,
            )
        }
    }

    /** Sends the device [action] and waits a moment for it to report that it is [done]; what it reports then. */
    private suspend fun Current.There.command(
        store: ProfileSyncStore,
        action: SendConnectCommandInputBody.Action,
        positionSeconds: Double? = null,
        done: (ConnectPlayback?) -> Boolean,
    ): ConnectPlayback? {
        val connect = app.connect.connectOf(store)
        reaching(playing.device.shownOn()) { connect.control(playing.device, action, positionSeconds) }
        return connect.awaitReport(playing.device.id, REPORT_WAIT, done)
    }

    // Playing on this phone.

    /**
     * Has [request] ready for the assistant to open, or plays on if the player in view already has that video. For a
     * profile that isn't open, [start] opens it before the assistant gets the answer.
     */
    private suspend fun playHere(store: ProfileSyncStore, request: PlaybackRequest): PlaybackStart {
        val open = app.connect.player(store)?.takeIf { it.slot.videoId == request.videoId }
        if (open != null) {
            request.startPositionSeconds?.let { open.seekTo((it * MILLIS).toLong()) }
            return resumeHere(store, open)
        }
        return started(store, request, START_READY_TO_OPEN, place = null, openPlayer = openPlayer(store, request))
    }

    private suspend fun resumeHere(store: ProfileSyncStore, playback: PhonePlayback): PlaybackStart {
        val told = playback.playOn()
        val status = if (told) playback.status.asStart() else START_READY_TO_OPEN
        return started(store, playback.asRequest(), status, place = null, openPlayer = reopenPlayer())
    }

    /**
     * Plays on where the viewer sees it, and waits until the player plays or Android refused it the sound, which pauses
     * it again. False for a hidden player, which is left as it is for the assistant to open.
     */
    private suspend fun PhonePlayback.playOn(): Boolean {
        if (!status.mayPlayOn(app.connect.playerInView(), isCasting)) return false
        play()
        settled { it.playing }
        return true
    }

    /** Waits a moment for the player to be as [done] says; its state follows a command only with its next event. */
    private suspend fun PhonePlayback.settled(done: (PlaybackStatus) -> Boolean) {
        withTimeoutOrNull(SETTLE_WAIT) { snapshotFlow { done(status) }.first { it } }
    }

    /**
     * Opens a new player for [request], in place of one that is open, over the app's pages, which Back then leads to
     * as when it was opened there. Quay builds the whole intent and nobody can change it; each is its own, so a later
     * one doesn't rewrite what an earlier answer opens.
     */
    private fun openPlayer(store: ProfileSyncStore, request: PlaybackRequest): PendingIntent {
        val pages = Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val player = app.connect.playerIntent(store.profileId.value, request)
        return pending(pages, PhonePlaybackActivity.replacingOpen(player))
    }

    /** Closes this phone's player, which saves where it stands; whether it is gone. */
    private suspend fun closeHere(store: ProfileSyncStore): Boolean {
        val playback = app.connect.player(store) ?: return true
        app.connect.closeOpenPlayer()
        return withTimeoutOrNull(STOP_WAIT) { while (app.connect.player(store) === playback) delay(POLL) } != null
    }

    /** Brings the open player to the front and plays on. */
    private fun reopenPlayer(): PendingIntent = pending(PhonePlaybackActivity.resumeIntent(app))

    private fun pending(vararg intents: Intent): PendingIntent {
        intents.first().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        intents.last().setIdentifier(UUID.randomUUID().toString())
        return PendingIntent.getActivities(app, 0, intents, PendingIntent.FLAG_IMMUTABLE)
    }

    // Playing on another device.

    private suspend fun playOn(place: WatchPlace, store: ProfileSyncStore, request: PlaybackRequest): PlaybackStart {
        val connect = app.connect.connectOf(store)
        val device = place.deviceOrThrow()
        reaching(place.name) { connect.playOn(device, place.receiverId, request) }
        return started(connect, place, store, request)
    }

    /**
     * Moves [playback], open on this phone, to [place]. The server moves only what it knows of, which this isn't while
     * another device holds playback: then it plays there from where it stands here. Nor would the server stop it here,
     * so its player closes as for any other move, once [place] took it.
     */
    private suspend fun moveFromHere(
        place: WatchPlace,
        store: ProfileSyncStore,
        playback: PhonePlayback,
    ): PlaybackStart {
        val connect = app.connect.connectOf(store)
        val held = connect.devices.value.any { it.id != connect.identity.id && it.playback != null }
        if (!held) return move(place, store, hereAsPlayback(store))
        return playOn(place, store, playback.asRequest()).also { app.connect.closeOpenPlayer() }
    }

    /** Moves [playing] to [place], or plays it on there if that is where it is. */
    private suspend fun move(place: WatchPlace, store: ProfileSyncStore, playing: RemotePlayback): PlaybackStart {
        val connect = app.connect.connectOf(store)
        val device = place.deviceOrThrow()
        if (playing.device.id == device.id && playing.device.casting == place.receiverId) {
            return resumeThere(store, playing)
        }
        reaching(place.name) { connect.move(playing, device, place.receiverId) }
        return started(connect, place, store, playing.asRequest())
    }

    private suspend fun resumeThere(store: ProfileSyncStore, playing: RemotePlayback): PlaybackStart {
        val report = if (playing.paused) {
            Current.There(playing, finished = false)
                .command(store, SendConnectCommandInputBody.Action.RESUME) { it?.paused == false }
        } else {
            playing.playback
        }
        val status = if (report?.paused == false) START_PLAYING else START_REQUESTED
        return started(store, playing.asRequest(), status, playing.device.shownOn())
    }

    /** Waits for [place] to say that it plays [request]; it was asked to. */
    private suspend fun started(
        connect: QuayConnect,
        place: WatchPlace,
        store: ProfileSyncStore,
        request: PlaybackRequest,
    ): PlaybackStart {
        val status = when (connect.awaitStart(place, request.videoId, START_WAIT)) {
            RemoteStart.PLAYING -> START_PLAYING

            RemoteStart.ASKED -> START_REQUESTED

            RemoteStart.CODE_NEEDED -> throw AssistantError.CODE_NEEDED.because(
                "${place.name} shows a code, as it does the first time. Open Quay on this phone" +
                    (if (store === openStore()) "" else ", switch to ${nameOf(store)}") +
                    " and enter it there within three minutes; then ${request.title} plays.",
            )

            RemoteStart.GONE -> throw AssistantError.DEVICE_UNREACHABLE.because(
                "${place.name} was asked to play ${request.title}, but went offline.",
            )
        }
        // A computer that casts already sends what it is asked to play to that television too.
        val shownOn = connect.devices.value.firstOrNull { it.id == place.device?.id }
            ?.takeIf { status == START_PLAYING }?.shownOn()
        return started(store, request, status, shownOn ?: place.name)
    }

    private fun WatchPlace.deviceOrThrow() = device?.takeIf { reachable }
        ?: throw AssistantError.DEVICE_UNREACHABLE.because(
            "$name can't play now. ${whyUnreachable().orEmpty()}" + if (profiles().size > 1) ASK_FOR_OTHERS else "",
        )

    /** The place called [text]; null for this phone. */
    private suspend fun placeCalled(text: String, store: ProfileSyncStore): WatchPlace? {
        if (isThisPhone(text)) return null
        val connect = onlineConnect(store)
            ?: throw AssistantError.SERVER_UNREACHABLE.because("Other devices can't be reached. $OFFLINE")
        return app.connect.known(store.profileId.value).with(connect.places()).oneCalled(text)
    }

    /** Whether [text] means this phone, and no other device that any profile here knows. */
    private fun isThisPhone(text: String): Boolean {
        val identity = app.connect.identity()
        val tablet = app.resources.configuration.smallestScreenWidthDp >= TABLET_WIDTH_DP
        val others = app.phoneAuth.profiles.value.flatMap { app.connect.known(it.id).places }.map { it.name }
        return text.trim() == identity.id || meansThisDevice(text, identity.name, tablet, others)
    }

    /** Where [playing] shows, as a place to play the next thing on. */
    private suspend fun placeOf(playing: RemotePlayback, store: ProfileSyncStore): WatchPlace? =
        app.connect.connectOf(store).places()
            .firstOrNull { it.device?.id == playing.device.id && it.receiverId == playing.device.casting }

    /** This phone's own playback once the server knows of it, as it has to for moving it. */
    private suspend fun hereAsPlayback(store: ProfileSyncStore): RemotePlayback {
        val connect = onlineConnect(store)
        connect?.awaitReport(connect.identity.id, REPORT_WAIT) { it != null }
        return connect?.playingHere() ?: throw AssistantError.SERVER_UNREACHABLE.because(OFFLINE)
    }

    private fun QuayConnect.places() = watchPlaces(identity.id, devices.value)

    /** The profile's Connect once it lists the devices; null when the server can't be reached. */
    private suspend fun onlineConnect(store: ProfileSyncStore): QuayConnect? {
        val connect = app.connect.connectOf(store)
        return connect.takeIf { it.awaitOnline(ONLINE_WAIT) }
    }

    /** Runs [send], a command to the device called [name]; a refusal or a lost connection is an answer of its own. */
    private suspend fun reaching(name: String, send: suspend () -> Unit) {
        try {
            send()
        } catch (refused: ConnectException) {
            throw AssistantError.DEVICE_UNREACHABLE
                .because("$name did not take it. ${refused.message.orEmpty()}", refused)
        } catch (lost: IOException) {
            throw AssistantError.SERVER_UNREACHABLE.because("$name was not asked. $OFFLINE", lost)
        }
    }

    // What every answer needs.

    private suspend fun started(
        store: ProfileSyncStore,
        request: PlaybackRequest,
        status: String,
        place: String? = null,
        openPlayer: PendingIntent? = null,
    ): PlaybackStart {
        val episode = store.episode(request.titleId, request.episodeId)
        return PlaybackStart(
            status = status,
            titleId = request.titleId,
            title = request.title,
            season = episode?.seasonNumber,
            episode = episode?.episodeNumber,
            startsAtSeconds = (request.startPositionSeconds ?: store.leftOffAt(request)).toInt(),
            device = place ?: hereName(store),
            profile = nameOf(store),
            onThisPhone = place == null,
            openPlayer = openPlayer,
        )
    }

    private suspend fun ProfileSyncStore.episode(titleId: String, episodeId: String?): ShowEpisode? =
        episodeId?.let { id ->
            session.database.read { titles().episodes(TitleId(titleId)) }.firstOrNull { it.id.value == id }
        }

    /** Where the player will start [request], as far as this phone knows; see [PhonePlayback]. */
    private suspend fun ProfileSyncStore.leftOffAt(request: PlaybackRequest): Double {
        val saved = session.database.read {
            progress().slot(profileId, TitleId(request.titleId), request.episodeId?.let(::EpisodeId))
        } ?: return 0.0
        val duration = saved.durationSeconds
        return if (duration != null && saved.positionSeconds >= duration - 1) 0.0 else saved.positionSeconds
    }

    private suspend fun hereName(store: ProfileSyncStore) = app.connect.connectOf(store).identity.name

    private fun PhonePlayback.asRequest() = PlaybackRequest(
        slot.titleId,
        slot.episodeId,
        slot.videoId,
        title,
        episode,
        startPositionSeconds = status.positionMs.toDouble() / MILLIS,
    )

    private fun RemotePlayback.asRequest() = PlaybackRequest(
        playback.titleId,
        playback.episodeId,
        playback.videoId,
        playback.title,
        playback.subtitle,
        startPositionSeconds = positionSeconds,
    )

    // Whose request it is.

    /**
     * Runs [block] for the profile the request is for ([askedProfile]), on the main thread, where the player lives,
     * with sync and Connect running meanwhile.
     */
    private suspend fun <T : Any> answer(
        named: String?,
        device: String? = null,
        block: suspend (ProfileSyncStore) -> T,
    ): T = app.connect.whileAsked { asProfile(askedProfile(named, device), block) }

    /** [answer], for what may come to play on this phone, where only the open profile can: then its profile opens. */
    private suspend fun start(
        named: String?,
        device: String?,
        block: suspend (ProfileSyncStore) -> PlaybackStart,
    ): PlaybackStart = app.connect.whileAsked {
        val profile = askedProfile(named, device)
        asProfile(profile, block).also { if (it.onThisPhone) openHere(profile, asked = named != null) }
    }

    /** The profiles signed in here. Quay may have been started for this call alone, so it waits for them to load. */
    private suspend fun signedIn(): List<ProfileChoice> {
        withTimeoutOrNull(OPEN_WAIT) { app.phoneAuth.state.first { it != PhoneAuthState.Starting } }
            ?: throw AssistantError.STILL_STARTING.because("Quay is still starting. Try again in a moment.")
        return profiles()
            .ifEmpty { throw AssistantError.NOT_SIGNED_IN.because("Nobody is signed in. Open Quay and sign in.") }
    }

    private fun openStore(): ProfileSyncStore? = (app.phoneAuth.state.value as? PhoneAuthState.SignedIn)?.store

    private fun ProfileChoice.isOpen() = openStore()?.profileId?.value == id

    private fun profiles() = app.phoneAuth.profiles.value.nameable()

    private fun nameOf(store: ProfileSyncStore): String =
        profiles().firstOrNull { it.id == store.profileId.value }?.name.orEmpty()

    /** The profile [named], or the one that the [device] named or what is open here says; see [askedFor]. */
    private suspend fun askedProfile(named: String?, device: String?): ProfileChoice {
        val profiles = signedIn()
        val elsewhere = device?.takeUnless(::isThisPhone)
        var online = false
        val asked = profiles.askedFor(named, elsewhere, openStore()?.profileId?.value) { profile ->
            val now = app.connect.placesNow(profile)
            if (now != null) online = true
            ProfilePlaces(app.connect.known(profile.id).with(now.orEmpty()), asOfNow = now != null)
        }
        if (asked is AskedProfile.NoSuchDevice && !online) {
            throw AssistantError.SERVER_UNREACHABLE.because("Other devices can't be reached. $OFFLINE")
        }
        return asked.orThrow(named ?: device.orEmpty(), profiles)
    }

    /** Runs [block] for [profile]: as it is open here, or else lent for this alone. */
    private suspend fun <T : Any> asProfile(profile: ProfileChoice, block: suspend (ProfileSyncStore) -> T): T {
        openStore()?.takeIf { it.profileId.value == profile.id }?.let { return block(it) }
        return app.phoneAuth.lend(profile) { store -> app.connect.lent(store) { block(store) } }
            ?: throw AssistantError.STILL_STARTING.because(
                "Quay is just opening or closing ${profile.name}'s profile. Try again in a moment.",
            )
    }

    /**
     * Opens [profile] in Quay for the player in the answer. What someone else watches on this phone closes for it only
     * if the profile was [asked] for by name.
     */
    private suspend fun openHere(profile: ProfileChoice, asked: Boolean) {
        if (profile.isOpen()) return
        val open = openStore()
        val playing = open?.let(app.connect::player)
        if (open != null && playing != null) {
            val inTheWay = "${nameOf(open)} has ${playing.title} open on this phone"
            val refusal = when {
                !asked -> "$inTheWay. Ask whether to close it. To play as ${profile.name} instead, give that profile."
                !closeHere(open) -> "$inTheWay, and it did not close. Try again."
                else -> null
            }
            if (refusal != null) throw AssistantError.PLAYING_FOR_ANOTHER.because(refusal)
        }
        // Cancelled halfway, it would leave Quay starting until its process ends.
        withContext(NonCancellable) { app.phoneAuth.choose(profile) }
        if (!profile.isOpen()) {
            throw AssistantError.PROFILE_NOT_CHOSEN.because(
                "Quay could not open ${profile.name}'s profile on this phone. Open Quay and pick it there.",
            )
        }
    }

    /**
     * How long to wait for what was watched elsewhere. A profile that isn't open may not have synced for weeks, and
     * its history decides what plays.
     */
    private fun ProfileSyncStore.catchUpTime(): Duration = if (this === openStore()) CATCH_UP else LENT_CATCH_UP

    private companion object {
        const val OFFLINE = "This phone has no connection to the Quay server."
        const val ASK_FOR_OTHERS =
            " Another profile may have one that can be reached: listDevices shows it. Ask before you use it."
        const val MILLIS = 1_000L
        const val TABLET_WIDTH_DP = 600
        const val SEEK_SLACK_SECONDS = 5.0

        /** How long a cold start may take to open the profile. */
        val OPEN_WAIT = 10.seconds

        /** How long to wait for what was watched on other devices; without it, what this phone knows counts. */
        val CATCH_UP = 3.seconds
        val LENT_CATCH_UP = 10.seconds
        val ONLINE_WAIT = 5.seconds

        /** How long another device may take to say that it plays: a television first opens its player. */
        val START_WAIT = 15.seconds

        /** How long a device that plays may take to report a pause, say. */
        val REPORT_WAIT = 3.seconds
        val SETTLE_WAIT = 1.seconds
        val STOP_WAIT = 3.seconds
        val POLL = 20.milliseconds
    }
}
