package quay.data.download

/**
 * Where a download goes in the queue: shows take turns, and each show's downloads go in episode order. With the
 * first three episodes of one show and the first two of another queued, they download E1, E1, E2, E2, E3. A film,
 * or a download queued without an order, is a show of its own.
 */
data class DownloadOrder(val show: String, val season: Int = 0, val episode: Int = 0) {
    internal fun encode() = "$show\n$season\n$episode"

    internal companion object {
        fun decode(text: String): DownloadOrder? {
            val parts = text.trim().lines()
            if (parts.size != 3 || parts[0].isEmpty()) return null
            val season = parts[1].toIntOrNull() ?: return null
            val episode = parts[2].toIntOrNull() ?: return null
            return DownloadOrder(parts[0], season, episode)
        }
    }
}

/** A download waiting for its turn; [queued] counts up as downloads are queued. Compared by identity. */
internal class DownloadTicket(val order: DownloadOrder, val queued: Long)

/**
 * The download to run next of [waiting]: of the show whose last download started longest ago (shows that have not
 * started one yet first, in the order they were queued), its earliest episode. [lastStarted] counts up per start.
 */
internal fun nextDownload(waiting: Collection<DownloadTicket>, lastStarted: Map<String, Long>): DownloadTicket? {
    val show = waiting.groupBy { it.order.show }.minWithOrNull(showTurn(lastStarted))?.value ?: return null
    return show.minWithOrNull(compareBy({ it.order.season }, { it.order.episode }, { it.queued }))
}

/** Shows whose last download started longest ago first, then those queued first. */
private fun showTurn(lastStarted: Map<String, Long>) = compareBy<Map.Entry<String, List<DownloadTicket>>>(
    { lastStarted[it.key] ?: -1L },
    { entry -> entry.value.minOf { it.queued } },
)
