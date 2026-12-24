package quay.ui.shared

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class TvCostProbe : TvAppTest() {
    private fun ComposeUiTest.cost(what: String) {
        mainClock.autoAdvance = false
        repeat(3) { mainClock.advanceTimeByFrame() }
        val ms = List(25) {
            val t = System.nanoTime()
            mainClock.advanceTimeByFrame()
            (System.nanoTime() - t) / 1e6
        }.sorted()
        mainClock.autoAdvance = true
        println("COST $what: median ${"%.1f".format(ms[12])} ms, max ${"%.1f".format(ms.last())} ms a frame")
    }

    private fun seasons(last: Int) = runBlocking {
        for (number in 2..last) {
            store.powerSync.execute("INSERT INTO seasons (id, title_id, number, name, overview, created_at, updated_at) VALUES ('season-$number', '$SHOW', $number, '{}', '{}', '$TS', '$TS')")
            store.powerSync.execute("INSERT INTO episodes (id, season_id, title_id, number, name, overview, created_at, updated_at) VALUES ('episode-$number-1', 'season-$number', '$SHOW', 1, '{}', '{}', '$TS', '$TS')")
        }
    }

    private fun menu(last: Int) {
        seasons(last)
        tvTest(WIDTH) {
            cost("Home")
            press(Key.DirectionDown)
            press(Key.Menu)
            cost("Home, a card's menu")
            back()
            press(Key.DirectionUp)
            openTitle()
            cost("title")
            pressUntil(Key.DirectionDown, "Season 1")
            cost("title, on the season button")
            press(Key.Enter)
            cost("title, season menu of $last")
            press(Key.DirectionDown)
            cost("title, season menu of $last, a key later")
        }
    }

    @Test
    fun short() = menu(2)

    @Test
    fun tall() = menu(20)
}
