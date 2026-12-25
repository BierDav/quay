import Quay.FakeServer.Awaiters
import Quay.FakeServer.TestLibrary
import Quay.FakeSync.FakeSync
import androidx.compose.ui.input.key.Key

/**
 * The walk that app/trace/walk.py does on a TV, here to see that its keys lead where they should in both kinds of pages, and why there
 * are frames: "Screens <folder> 1080 walk [android]". For each step the frames until all is at rest, and who waited for them.
 */
internal fun walk(tv: Tv, sync: FakeSync, android: Boolean) {
    tv.waitForText("Who’s watching?")
    tv.goTo("Bob", listOf(Key.DirectionRight))
    tv.press(Key.Enter)
    tv.waitForText(if (android) "Explore" else "Start watching")
    TestLibrary.Fill(sync, true)
    TestLibrary.FillMany(sync, 60)
    tv.waitForText("Low tide")
    tv.frames(120)
    tv.picture("walk-0-home")
    val perRow = if (android) 1 else 2
    step(tv, "at rest on Home, 3 s", null, 1, 180)
    step(tv, "Home, Down", Key.DirectionDown, 10 * perRow, 60)
    tv.picture("walk-1-down")
    step(tv, "Home, Up", Key.DirectionUp, 10 * perRow, 40)
    atTop(tv)
    step(tv, "Home, to the second row", Key.DirectionDown, if (android) 2 else 3, 40)
    step(tv, "Home, Right in a row", Key.DirectionRight, 15, 60)
    tv.picture("walk-2-right")
    val card = tv.focused()
    step(tv, "a card's page opens", Key.Enter, 1, 120)
    tv.waitFor("page's button") { "Play" in tv.focused() || "Resume" in tv.focused() || "atch" in tv.focused() }
    tv.picture("walk-3-page")
    step(tv, "page, Down", Key.DirectionDown, 10, 60)
    tv.picture("walk-4-page-down")
    step(tv, "page, Up", Key.DirectionUp, 10, 40)
    println("== Back closes the page")
    count(tv, 90) { tv.back() }
    tv.picture("walk-5-back")
    expect(card, tv.focused(), "the card")
    println("== to the sidebar's Search")
    for (i in 1..if (android) 4 else 6) tv.press(Key.DirectionUp)
    atTop(tv)
    if (android) tv.back() else for (i in 1..2) tv.press(Key.DirectionLeft)
    // Home is above Search in the shared pages, and below it in Android TV's.
    if (!android) for (i in 1..2) tv.press(Key.DirectionUp)
    tv.press(if (android) Key.DirectionUp else Key.DirectionDown)
    expect("Search", tv.focused(), "in the sidebar")
    step(tv, "Search opens", Key.Enter, 1, 90)
    step(tv, "Search, Down", Key.DirectionDown, 7, 60)
    tv.picture("walk-6-search")
    step(tv, "Search, Up", Key.DirectionUp, 7, 40)
    println("== Back closes Search")
    count(tv, 90) { tv.back() }
    tv.picture("walk-7-end")
    if (android) {
        // The way to Account that whoever compares two versions on a TV takes, from any row.
        for (i in 1..3) tv.press(Key.DirectionDown)
        for (i in 1..4) tv.press(Key.DirectionUp)
        atTop(tv)
        tv.back()
        tv.press(Key.DirectionDown)
        expect("Account", tv.focused(), "in the sidebar")
        tv.press(Key.Enter)
        tv.waitForText("Who’s watching?")
        tv.picture("walk-8-account")
        tv.back()
        tv.frames(90)
        atTop(tv)
    }
    expect(false, tv.left, "left the app")
}

/** The first picture's button, which says what its title offers. */
private fun atTop(tv: Tv) = check("Explore" in tv.focused() || "Start watching" in tv.focused()) { "Not at the top, but on ${tv.focused()}" }

private fun step(tv: Tv, name: String, key: Key?, times: Int, frames: Int) {
    println("== $name")
    for (i in 1..times) count(tv, frames) { if (key != null) tv.send(key) }
}

/** How many of [frames] calls drew after [act], and who asked for how many of them. */
private fun count(tv: Tv, frames: Int, act: () -> Unit) {
    val asked = LinkedHashMap<String, Int>()
    var drawn = 0
    var last = 0
    var at = 0
    tv.watched = { host ->
        drawn++
        last = at
        val who = Awaiters.Of(host)
        for (i in 0 until who.size) asked[who[i]] = (asked[who[i]] ?: 0) + 1
        if (who.size == 0) asked["nobody: something changed"] = (asked["nobody: something changed"] ?: 0) + 1
    }
    act()
    for (i in 1..frames) {
        at = i
        tv.frames(1)
    }
    tv.watched = null
    println("$drawn drawn, the last after $last of $frames, focus on ${tv.focused().take(40)}")
    for ((who, times) in asked.entries.sortedByDescending { it.value }.take(6)) println("      $times x $who")
}
