import Quay.FakeServer.Awaiters
import Quay.FakeServer.TestLibrary
import Quay.FakeSync.FakeSync
import androidx.compose.ui.input.key.Key

/**
 * The walk that app/trace/walk.py does on a TV, here to see why there are frames: "Screens <folder> 1080 walk". For each step the
 * frames until all is at rest, and who waited for them.
 */
internal fun walk(tv: Tv, sync: FakeSync) {
    tv.waitForText("Bob")
    tv.goTo("Bob", listOf(Key.DirectionRight))
    tv.press(Key.Enter)
    tv.waitForText("Start watching")
    TestLibrary.Fill(sync, true)
    TestLibrary.FillMany(sync, 60)
    tv.waitForText("Continue watching")
    tv.frames(120)
    tv.picture("walk-0-home")
    step(tv, "at rest on Home, 3 s", null, 1, 180)
    step(tv, "Home, Down", Key.DirectionDown, 10, 90)
    tv.picture("walk-1-down")
    step(tv, "Home, Up", Key.DirectionUp, 10, 40)
    step(tv, "Home, Down again", Key.DirectionDown, 3, 40)
    step(tv, "Home, Right in a row", Key.DirectionRight, 15, 60)
    tv.picture("walk-2-right")
    step(tv, "a card's page opens", Key.Enter, 1, 120)
    tv.picture("walk-3-page")
    step(tv, "page, Down", Key.DirectionDown, 10, 90)
    tv.picture("walk-4-page-down")
    step(tv, "page, Up", Key.DirectionUp, 10, 40)
    println("== Back closes the page")
    count(tv, 90) { tv.back() }
    tv.picture("walk-5-back")
    tv.open("Home")
    step(tv, "Home, Left to the sidebar", Key.DirectionLeft, 1, 40)
    step(tv, "the sidebar, Down", Key.DirectionDown, 1, 40)
    tv.open("Search")
    count(tv, 90) {}
    step(tv, "Search, Down", Key.DirectionDown, 7, 60)
    tv.picture("walk-6-search")
}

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
