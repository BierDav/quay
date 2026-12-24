package io.github.bierdav.quay

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.Dispatchers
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
import quay.ui.i18n.LanguageMapping
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.assistant.TitleChoice
import quay.ui.shared.assistant.chooseTitle
import quay.ui.shared.assistant.goOnAfter
import quay.ui.shared.assistant.searchLibrary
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
 */
@RequiresApi(Build.VERSION_CODES.BAKLAVA)
@OptIn(UnstableApi::class)
internal class Assistant(private val app: QuayApplication) {
    private val language get() = LanguageMapping
        .resolve(app.languageSettings.selectedTag.value, Locale.getDefault().toLanguageTag()).contentLanguage

    suspend fun search(query: String): LibrarySearchResult = answer { store ->
        val found = store.searchLibrary(query, CATCH_UP)
        if (found.isEmpty()) TitleChoice.NoSuchTitle.orThrow(query, language)
        LibrarySearchResult(found.map { it.asLibraryTitle(language) })
    }

    suspend fun play(title: String, season: Int?, episode: Int?, fromStart: Boolean, device: String?): PlaybackStart =
        answer { store ->
            // Named first: a device that isn't there says so before anything is looked up.
            val place = device?.let { placeCalled(it, store) }
            store.catchUp(CATCH_UP)
            val choice = store.chooseTitle(title, season, episode, language).orThrow(title, language)
            val request = if (fromStart) choice.request.copy(startPositionSeconds = 0.0) else choice.request
            if (place == null) playHere(store, request) else playOn(place, store, request)
        }

    suspend fun goOn(device: String?): PlaybackStart = answer { store ->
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
        store.catchUp(CATCH_UP)
        val request = store.goOnAfter(finished, language)
            ?: throw AssistantError.NOTHING_TO_CONTINUE.because("Nothing was started that isn't finished.")
        return if (place == null) playHere(store, request) else playOn(place, store, request)
    }

    suspend fun devices(): PlaybackDevices = answer { store ->
        val connect = onlineConnect(store)
        val places = app.connect.known().with(connect?.places().orEmpty()).sortedByDescending { it.reachable }
        val self = PlaybackDevice(
            deviceId = app.connect.connectOf(store).identity.id,
            name = app.connect.connectOf(store).identity.name,
            kind = DEVICE_THIS_PHONE,
            reachable = true,
            nowPlaying = app.connect.player()?.title,
            whyUnreachable = null,
        )
        PlaybackDevices(
            listOf(self) + places.map { place ->
                PlaybackDevice(
                    deviceId = place.id,
                    name = place.name,
                    kind = place.kind.asDeviceKind(),
                    reachable = place.reachable,
                    // What a computer casts shows on the television, not on itself.
                    nowPlaying = place.device?.takeIf { it.casting == place.receiverId }?.playback?.title,
                    whyUnreachable = if (connect == null) OFFLINE else place.whyUnreachable(),
                )
            },
        )
    }

    suspend fun nowPlaying(): NowPlaying = answer { store -> current(store).now(store) }

    suspend fun pause(): NowPlaying = answer { store ->
        val current = current(store)
        when (current) {
            is Current.Here -> {
                current.playback.pause()
                current.playback.settled { !it.showsPause }
            }

            is Current.There -> current.command(store, SendConnectCommandInputBody.Action.PAUSE) { it?.paused != false }
        }
        current.latest(store).now(store)
    }

    suspend fun resume(): NowPlaying = answer { store ->
        val current = current(store, toResume = true)
        val plays = when (current) {
            is Current.Here -> current.playback.playOn()

            is Current.There -> {
                current.command(store, SendConnectCommandInputBody.Action.RESUME) { it?.paused != true }
                true
            }
        }
        val now = current.latest(store).now(store)
        if (plays) now else now.copy(state = STATE_READY_TO_OPEN)
    }

    suspend fun stop(): NowPlaying = answer { store ->
        val current = current(store)
        val before = current.now(store)
        val stopped = when (current) {
            is Current.Here -> {
                app.connect.closeOpenPlayer()
                withTimeoutOrNull(STOP_WAIT) { while (app.connect.player() === current.playback) delay(POLL) } != null
            }

            // Offline, this phone no longer hears what plays there, which is not a stop.
            is Current.There ->
                current.command(store, SendConnectCommandInputBody.Action.STOP) { it == null } == null &&
                    app.connect.connectOf(store).online.value
        }
        // A device that says nothing may still play: then its own last report is the answer.
        if (stopped) before.copy(state = STATE_STOPPED, openPlayer = null) else current.latest(store).now(store)
    }

    suspend fun seek(positionSeconds: Int?, offsetSeconds: Int?): NowPlaying = answer { store ->
        if ((positionSeconds == null) == (offsetSeconds == null)) {
            throw AssistantError.INVALID_POSITION.because("Give either positionSeconds or offsetSeconds.")
        }
        val current = current(store)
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
                current.latest(store).now(store)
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

    /** What plays or is paused now, or the error that says why there is nothing to control. */
    private suspend fun current(store: ProfileSyncStore, toResume: Boolean = false): Current =
        currentOrNull(store, toResume) ?: throw if (app.connect.connectOf(store).online.value) {
            AssistantError.NOTHING_PLAYING.because("Nothing plays or is paused on any device.")
        } else {
            AssistantError.SERVER_UNREACHABLE.because(
                "Nothing plays on this phone, and what other devices play is unknown: $OFFLINE",
            )
        }

    private suspend fun currentOrNull(store: ProfileSyncStore, toResume: Boolean = false): Current? {
        val here = app.connect.player()
        // In view, Quay has been running and would have heard if another device had taken over.
        val inView = app.connect.playerInView()
        val wait = if (inView) Duration.ZERO else ONLINE_WAIT
        val now = app.connect.connectOf(store).playingNow(here?.status, inView, wait) { there ->
            store.catchUp(CATCH_UP)
            here != null && store.watchedLater(here.asRequest(), there.asRequest())
        }
        return when (val current = if (toResume) now?.toResume(here?.status) else now) {
            is PlayingNow.Here -> here?.let { Current.Here(it, current.finished) }
            is PlayingNow.There -> Current.There(current.playing, current.finished)
            null -> null
        }
    }

    /** The same player after a command, or what the other device says by now. */
    private suspend fun Current.latest(store: ProfileSyncStore): Current = when (this) {
        is Current.Here -> this

        is Current.There -> {
            val connect = app.connect.connectOf(store)
            connect.devices.value.firstOrNull { it.id == playing.device.id }?.let(connect::remoteOf)
                ?.let { Current.There(it, finished) } ?: current(store)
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

    /** Has [request] ready for the assistant to open, or plays on if the player in view already has that video. */
    private suspend fun playHere(store: ProfileSyncStore, request: PlaybackRequest): PlaybackStart {
        val open = app.connect.player()?.takeIf { it.slot.videoId == request.videoId }
        if (open != null) {
            request.startPositionSeconds?.let { open.seekTo((it * MILLIS).toLong()) }
            return resumeHere(store, open)
        }
        return started(store, request, START_READY_TO_OPEN, place = null, openPlayer = openPlayer(request))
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
    private fun openPlayer(request: PlaybackRequest): PendingIntent? = app.connect.playerIntent(request)?.let {
        val pages = Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        pending(pages, PhonePlaybackActivity.replacingOpen(it))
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
                "${place.name} shows a code, as it does the first time. Open Quay on this phone and enter it there " +
                    "within three minutes; then ${request.title} plays.",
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
        ?: throw AssistantError.DEVICE_UNREACHABLE.because("$name can't play now. ${whyUnreachable().orEmpty()}")

    /** The place called [text]; null for this phone. */
    private suspend fun placeCalled(text: String, store: ProfileSyncStore): WatchPlace? {
        val identity = app.connect.connectOf(store).identity
        val tablet = app.resources.configuration.smallestScreenWidthDp >= TABLET_WIDTH_DP
        val others = app.connect.known().places.map { it.name }
        if (text.trim() == identity.id || meansThisDevice(text, identity.name, tablet, others)) return null
        val connect = onlineConnect(store)
            ?: throw AssistantError.SERVER_UNREACHABLE.because("Other devices can't be reached. $OFFLINE")
        return app.connect.known().with(connect.places()).oneCalled(text)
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

    /**
     * Runs [block] for the open profile, on the main thread, where the player lives, with sync and Connect running
     * meanwhile. Quay may have been started for this call alone, so it waits for the profile to open.
     */
    private suspend fun <T> answer(block: suspend (ProfileSyncStore) -> T): T = withContext(Dispatchers.Main) {
        app.connect.whileAsked {
            val state = withTimeoutOrNull(OPEN_WAIT) { app.phoneAuth.state.first { it != PhoneAuthState.Starting } }
            when (state) {
                is PhoneAuthState.SignedIn -> block(state.store)

                is PhoneAuthState.ChoosingProfile -> throw AssistantError.PROFILE_NOT_CHOSEN.because(
                    "Several people use Quay on this phone. Open Quay and pick who is watching.",
                )

                null -> throw AssistantError.STILL_STARTING.because("Quay is still starting. Try again in a moment.")

                else -> throw AssistantError.NOT_SIGNED_IN.because("Nobody is signed in. Open Quay and sign in.")
            }
        }
    }

    private companion object {
        const val OFFLINE = "This phone has no connection to the Quay server."
        const val MILLIS = 1_000L
        const val TABLET_WIDTH_DP = 600
        const val SEEK_SLACK_SECONDS = 5.0

        /** How long a cold start may take to open the profile. */
        val OPEN_WAIT = 10.seconds

        /** How long to wait for what was watched on other devices; without it, what this phone knows counts. */
        val CATCH_UP = 3.seconds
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
