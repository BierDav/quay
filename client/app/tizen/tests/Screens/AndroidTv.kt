import Quay.FakeServer.FakeQuay
import Quay.FakeServer.TestLibrary
import Quay.FakeSync.FakeSync
import System.IO.Directory
import androidx.compose.ui.input.key.Key
import quay.tizen.auth.TizenAuthState

/** Android TV's own screens (ui/tv) in the Samsung app, `-p:QuayTvScreens=android`: signing in, the pages and the player. */
@Suppress("LongMethod") // One page after the other.
internal fun androidTv(pictures: String, server: FakeQuay, sync: FakeSync) {
    val data = Directory.CreateTempSubdirectory("quay-android-tv").FullName
    server.Picture = testPicture()
    artworkFrom(server.Url + "/images")
    screen("Android TV: without an address, the field for it has the focus") {
        val typing = Directory.CreateTempSubdirectory("quay-android-typing").FullName
        withTv("", typing, pictures, android = true) { tv ->
            tv.waitForText("Sign in")
            tv.waitFor("focus on the address") { tv.focused() == "[https://]" }
            tv.picture("a1-address")
            tv.type("127.0.0.1:1") // behind it
            tv.waitForText("[https://127.0.0.1:1]")
            tv.press(Key.Enter)
            tv.waitForText("Can’t reach Quay")
            tv.picture("a1-unreachable")
            tv.back()
            expect(true, tv.left, "left the app")
        }
    }
    var deviceId = ""
    screen("Android TV: the code shows, and an approval signs in") {
        withTv(server.Url, data, pictures, android = true) { tv ->
            tv.waitForText("ABCD-EFGH")
            tv.waitFor("focus on the button") { "Use the sign-in page here" in tv.focused() }
            tv.picture("a2-code")
            tv.press(Key.Enter)
            expect(listOf("https://quay.example.test/pair"), tv.opened, "opened in the TV's browser")
            server.AnswerNextPoll("approved")
            tv.waitFor("signed-in profile") { tv.auth.state.value is TizenAuthState.SignedIn }
            tv.waitForText("Explore")
            tv.waitFor("one signed-in TV on Connect") { server.ConnectedDevices == 1 }
            deviceId = checkNotNull(server.Last("connectSocket", "query", "id"))
            check(deviceId.startsWith("tizen-"))
            expect("tv", server.Last("connectSocket", "query", "kind"), "device kind")
            expect("Wohnzimmer", server.Last("connectSocket", "query", "name"), "device name")
            tv.waitFor("focus on Explore") { "Explore" in tv.focused() }
        }
    }
    val previous = server.RequestCount("connectSocket")
    withTv(server.Url, data, pictures, android = true) { tv ->
        tv.waitFor("same TV after reopening") {
            server.RequestCount("connectSocket") > previous && server.ConnectedDevices == 1
        }
        expect(deviceId, server.Last("connectSocket", "query", "id"), "persistent TV identity")
        androidPages(tv, sync, server)
    }
}

@Suppress("LongMethod")
private fun androidPages(tv: Tv, sync: FakeSync, server: FakeQuay) {
    val down = listOf(Key.DirectionDown)
    page(tv, "Android TV: Add profile signs in another one, and Back leaves it", null) {
        tv.waitFor("focus on Explore") { "Explore" in tv.focused() }
        rail(tv, "Account")
        tv.waitFor("focus on the open profile") { "Alice" in tv.focused() }
        tv.goTo("Add profile", listOf(Key.DirectionRight))
        tv.press(Key.Enter)
        tv.waitForText("Back to profiles")
        tv.waitFor("previous profile disconnected") { server.ConnectedDevices == 0 }
        tv.picture("a3-second-profile")
        tv.back()
        tv.waitForText("Who’s watching?")
        tv.goTo("Add profile", listOf(Key.DirectionRight))
        tv.press(Key.Enter)
        tv.waitForText("Back to profiles")
        server.AnswerNextPoll("approved-bob")
        tv.waitFor("second profile") { (tv.auth.state.value as? TizenAuthState.SignedIn)?.name == "Bob" }
        tv.waitFor("new profile online") { server.ConnectedDevices == 1 }
        TestLibrary.Fill(sync, true)
        tv.waitForText("Low tide") // the first row; the others are below the screen's edge
        tv.waitFor("focus on Explore") { "Explore" in tv.focused() }
        tv.picture("a4-home")
    }
    page(tv, "Android TV: Home's rows, the hero's slides and the sidebar", null) {
        tv.showPreviewSlide()
        tv.checkPreview(muted = false)
        tv.hideDuringPreview()
        tv.press(Key.DirectionRight)
        tv.waitForText("Serie")
        tv.waitFor("preview released on the next slide") { !tv.player.isOpen }
        tv.press(Key.DirectionLeft)
        tv.press(Key.DirectionDown)
        tv.picture("a5-continue-watching")
        tv.goTo("Film", down)
        tv.picture("a6-feed")
        tv.back()
        tv.waitFor("focus on Explore") { "Explore" in tv.focused() }
        tv.back()
        tv.waitFor("focus on the sidebar") { "Home" in tv.focused() }
        tv.picture("a7-sidebar")
        tv.press(Key.DirectionRight)
        tv.waitFor("focus on the page") { "Home" !in tv.focused() }
        toTop(tv)
    }
    page(tv, "Android TV: a film's page, its reviews and the way back", null) {
        tv.showPreviewSlide()
        tv.press(Key.Enter)
        tv.waitForText("A hacker learns the truth.")
        tv.waitFor("focus on Play") { "Play" in tv.focused() }
        tv.waitFor("the film's ratings") { "83%" in tv.texts() && "16+" in tv.texts() }
        tv.picture("a8-film")
        for (label in listOf("Trailer", "Watchlist", "Like", "Dislike", "Mark as watched")) {
            tv.press(Key.DirectionRight)
            tv.waitFor("focus on $label") { label in tv.focused() }
        }
        tv.picture("a8-actions")
        tv.goTo("Play", listOf(Key.DirectionLeft))
        tv.goTo("Noel Winter", down)
        tv.picture("a9-reviews")
        tv.press(Key.Enter)
        tv.waitForText("Scan to read it on TMDB")
        tv.picture("a10-review")
        for (i in 1..3) tv.press(Key.DirectionDown)
        tv.picture("a10-review-scrolled")
        tv.back()
        tv.waitForNo("Scan to read it on TMDB")
        tv.waitFor("focus on the card") { "Noel Winter" in tv.focused() }
        // Trailer is right above the card, and Play beside it.
        tv.goTo("Play", listOf(Key.DirectionUp, Key.DirectionLeft))
    }
    page(tv, "Android TV: an unfinished film becomes playable through Connect", null) {
        val film = "01950000-0000-7000-8000-000000000101"
        val ready = "01950000-0000-7000-8000-000000000201"
        val live = "01950000-0000-7000-8000-000000000299"
        sync.Remove("library", "videos", ready)
        tv.waitForText("Not available yet")
        fun processing(seconds: Int) {
            val row = """{"id":"$live","titleId":"$film","state":"packaging","stage":"packaging","progress":0.5,"durationSeconds":7200,"playableSeconds":$seconds,"createdAt":"2026-12-22T09:00:00Z"}"""
            server.SendConnectEvent("""{"event":"processing","data":[$row]}""")
        }
        processing(0)
        tv.waitForText("Packaging")
        val before = server.RequestCount("startPlayback")
        tv.press(Key.Enter)
        expect(before, server.RequestCount("startPlayback"), "no playable segments yet")
        processing(120)
        tv.waitFor("playable unfinished film") { "Play" in tv.focused() }
        server.LiveVideo = live
        try {
            tv.press(Key.Enter)
            tv.waitFor("playing unfinished film") { tv.player.playing }
            expect("/v1/videos/$live/playback", server.LastPath("startPlayback"), "live video selected")
            tv.media("XF86AudioStop")
            tv.waitFor("closed unfinished film") { !tv.player.isOpen }
        } finally {
            server.LiveVideo = null
            TestLibrary.Fill(sync, true)
            server.SendConnectEvent("""{"event":"processing","data":[]}""")
        }
        tv.waitForNo("Packaging")
        tv.waitFor("ready film restored") { "Play" in tv.focused() || "Resume" in tv.focused() }
    }
    page(tv, "Android TV: the player opens, docks and comes back", null) {
        val player = tv.player
        tv.press(Key.Enter)
        tv.waitFor("playing film") { player.playing && player.positionMs > 5_000 }
        tv.waitFor("hidden controls") { tv.isHole(50, 50) && tv.isHole(50, 93) }
        tv.press(Key.Enter)
        expect(false, player.playing, "playing after OK")
        tv.picture("a11-player")
        check(tv.texts().any { " / 2:00:00" in it && !it.startsWith("00:00") }) { "The clock stands still: ${tv.texts()}" }
        tv.media("XF86AudioPlay")
        tv.waitFor("hidden controls") { "Video" in tv.focused() && "Pause" !in tv.focused() && tv.isHole(50, 50) }
        tv.back()
        tv.waitForText("A hacker learns the truth.")
        tv.waitFor("focus on the page's button") { "Play" in tv.focused() || "Resume" in tv.focused() }
        tv.picture("a12-docked")
        val opened = player.opened
        tv.back()
        tv.waitForNo("A hacker learns the truth.")
        // Longer than the delay before Home would open its own video.
        tv.frames(1_500 / FRAME_MS)
        expect(opened, player.opened, "Home left the docked film alone")
        check(player.playing && !player.cropped)
        tv.back()
        tv.waitFor("full screen") { tv.isHole(50, 50) && "Video" in tv.focused() }
        tv.media("XF86AudioStop")
        tv.waitFor("closed player") { !player.isOpen }
        // On Android TV too: the pages only know that one of them had the focus, not which item.
        tv.waitFor("focus on the sidebar") { tv.focused() in SIDEBAR }
        tv.press(Key.DirectionRight)
        toTop(tv)
    }
    page(tv, "Android TV: a series and its episodes", null) {
        tv.goTo("Harbour", down)
        tv.press(Key.Enter)
        tv.waitFor("focus on the next episode") { "S01E02" in tv.focused() }
        tv.picture("a13-series")
        // Beside the first button, not below it: Down leads to the seasons.
        tv.goTo("Trailer", listOf(Key.DirectionRight))
        tv.picture("a13-trailer")
        tv.playTrailer(server)
        tv.press(Key.DirectionDown)
        tv.picture("a14-episodes")
        check("Trailer" !in tv.focused()) { "Down stays on ${tv.focused()}" }
        tv.press(Key.DirectionUp)
        tv.waitFor("focus on the last title button used") { "Trailer" in tv.focused() }
        tv.back()
        tv.waitFor("focus on the card") { "Harbour" in tv.focused() }
        tv.back()
    }
    page(tv, "Android TV: Search finds something and opens it", null) {
        rail(tv, "Search", listOf(Key.DirectionDown, Key.DirectionRight))
        tv.picture("a15-search-at-once")
        check(tv.focused() !in SIDEBAR && tv.focused() != "nothing") { "The arrows after opening it lead to ${tv.focused()}" }
        tv.goTo("[]", listOf(Key.DirectionUp))
        tv.picture("a15-search")
        tv.type("matrix")
        tv.waitForText("Results")
        tv.frames(60) // The search only starts a moment after the last letter, and until then the cards are the old ones.
        tv.waitForText("Matrix")
        tv.press(Key.DirectionDown)
        tv.picture("a16-results")
        check("Matrix" in tv.focused()) { "Down leads to ${tv.focused()}" }
        tv.press(Key.Enter)
        tv.waitForText("A hacker learns the truth.")
        tv.picture("a16-opened")
        tv.back()
        tv.waitFor("focus on the result") { "Matrix" in tv.focused() }
    }
    page(tv, "Android TV: Account and its settings", null) {
        rail(tv, "Account")
        tv.waitFor("focus on the open profile") { "Bob" in tv.focused() }
        tv.picture("a17-account-card")
        tv.goTo("Settings", listOf(Key.DirectionUp))
        tv.picture("a18-account-button")
        tv.press(Key.Enter)
        tv.waitForText("The profile with the star opens")
        tv.picture("a19-settings")
        val first = tv.focused()
        for (i in 1..3) tv.press(Key.DirectionDown)
        tv.picture("a19-settings-down")
        check(tv.focused() != first) { "Down stays on $first" }
        tv.back()
        tv.waitForText("Who’s watching?")
        tv.waitFor("focus on the open profile") { "Bob" in tv.focused() } // as on Android TV
        tv.goTo("Settings", listOf(Key.DirectionUp))
        tv.atOnce(listOf(Key.Enter, Key.DirectionDown, Key.DirectionDown, Key.DirectionDown))
        tv.waitForText("The profile with the star opens")
        tv.picture("a19-settings-at-once")
        check(tv.focused() !in SIDEBAR && tv.focused() != "nothing") { "The arrows after opening it lead to ${tv.focused()}" }
        tv.goTo("Add profile", down)
        tv.back()
        tv.waitForText("Who’s watching?")
        tv.back()
        tv.waitFor("focus on Home") { "Explore" in tv.focused() }
        expect(false, tv.left, "left the app")
    }
    page(tv, "Android TV: Connect reconnects and a phone operates the player", null) {
        tv.showPreviewSlide()
        val before = server.RequestCount("connectSocket")
        server.CloseSockets()
        tv.waitFor("Connect after server restart") {
            server.RequestCount("connectSocket") > before && server.ConnectedDevices == 1
        }
        val device = server.Last("connectSocket", "query", "id")
        val film = "01950000-0000-7000-8000-000000000101"
        val video = "01950000-0000-7000-8000-000000000201"
        val media = """{"title":"The Matrix","titleId":"$film","videoId":"$video"}"""
        fun command(action: String, fields: String = "") {
            server.SendConnectEvent("""{"event":"command","data":{"id":"test-$action","from":"phone","action":"$action"$fields}}""")
        }
        tv.waitFor("preview on Home") { tv.player.playing && tv.player.cropped }
        command("play", ""","media":$media,"positionSeconds":12.5""")
        tv.waitFor("phone replaced the preview") {
            tv.player.playing && !tv.player.cropped && tv.player.positionMs in 12_500L..30_000L
        }
        tv.waitFor("reported playing video with duration") { server.ReportedPlayback(video, false) }
        expect("/v1/connect/devices/$device/playback", server.LastPath("reportConnectPlayback"), "report device")
        command("pause")
        tv.waitFor("phone paused playback and received confirmation") {
            !tv.player.playing && tv.player.isOpen && server.ReportedPlayback(video, true)
        }
        command("seek", ""","positionSeconds":90""")
        tv.waitFor("phone sought to 90 seconds") { tv.player.positionMs == 90_000L }
        command("resume")
        tv.waitFor("phone resumed playback") { tv.player.playing }
        command("stop")
        tv.waitFor("phone stopped playback") { !tv.player.isOpen }
        tv.waitFor("cleared playback report") { video !in server.Last("reportConnectPlayback", "body", "").orEmpty() }
    }
}

/** Home can advance while focus is in the sidebar. Only Matrix has a preview in listHomeHero.json. */
private fun Tv.showPreviewSlide() {
    toTop(this)
    // Both titles are composed during the crossfade. The shelf card is called "The Matrix".
    waitFor("a settled featured title") {
        val shown = texts()
        ("Matrix" in shown) != ("Serie" in shown)
    }
    if ("Serie" in texts()) press(Key.DirectionLeft)
    waitFor("the featured film") { "Matrix" in texts() && "Serie" !in texts() }
}

/** On Home, to the first picture's button. */
private fun toTop(tv: Tv) = tv.goTo("Explore", listOf(Key.DirectionUp))

private val SIDEBAR = listOf("Search", "Home", "Account")

/** Opens a destination of the sidebar from a page without anything open over it, and presses [then] while it is still opening. */
private fun rail(tv: Tv, name: String, then: List<Key> = emptyList()) {
    // A title's page, which a test that failed may have left open, has no sidebar.
    for (i in 0..3) if ("Account" !in tv.texts()) tv.back()
    for (i in 0..11) {
        if (tv.focused() in SIDEBAR) break
        tv.press(if (tv.focused().startsWith("[")) Key.DirectionDown else Key.DirectionLeft)
        // On Home's first picture, Left turns the slides. Back leads to the sidebar.
        if ("Explore" in tv.focused()) tv.back()
    }
    for (i in 1..2) tv.press(Key.DirectionUp)
    tv.goTo(name, listOf(Key.DirectionDown))
    tv.atOnce(listOf(Key.Enter) + then)
}
