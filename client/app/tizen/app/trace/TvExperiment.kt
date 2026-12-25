package quay.ui.shared.tv

import kotlin.concurrent.Volatile

/** Leaves parts of the TV's pages out, to see what they cost. Only in builds for measuring (client/app/tizen/app/trace/patch.py). */
object TvExperiment {
    const val NO_RING = 8
    const val RING_JUMPS = 16
    const val CARDS_STAY = 32
    const val HERO_STAYS = 64

    /** Next rows and cards are composed when a key scrolls to them, not in the time that frames leave (the TV host's RowPreparation). */
    const val NOT_PREPARED = 256

    /** The ring looked where the focus is, and the ring moved: why there was a frame. */
    const val RING_LOOKED = 1
    const val RING_MOVED = 2

    @Volatile
    var switches = 0
    private var marks = 0

    fun has(switch: Int): Boolean = switches and switch != 0

    fun mark(what: Int) {
        marks = marks or what
    }

    fun takeMarks(): Int = marks.also { marks = 0 }
}
