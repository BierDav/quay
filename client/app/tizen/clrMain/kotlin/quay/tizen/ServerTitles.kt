package quay.tizen

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import quay.api.generated.models.TitleDetailDTO
import quay.data.model.LocalizedText
import quay.data.model.TitleDetail
import quay.data.model.TitleId
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.repository.LibraryRepository
import quay.api.generated.models.LocalizedText as ServerText

/**
 * The library [local], and for a title that isn't in it what the server says ([fetch]): a TV that hasn't synced has no titles, and
 * the page of one would show neither a name nor a text.
 */
internal class ServerTitles(private val local: LibraryRepository, private val fetch: suspend (String) -> TitleDetailDTO) :
    LibraryRepository {
    private val shown = MutableStateFlow(0)

    /** How many of the pages that are open show what only the server knows, so without anything to play. */
    val pagesWithoutLibrary: StateFlow<Int> = shown.asStateFlow()

    override fun watchLibrary(): Flow<List<TitleSummary>> = local.watchLibrary()

    override fun watchTitle(titleId: TitleId): Flow<TitleDetail?> = flow {
        var server: TitleDetail? = null
        var asked = false
        var counted = false
        try {
            local.watchTitle(titleId).collect { title ->
                if (title == null && !asked) {
                    asked = true
                    server = ask(titleId)
                }
                val missing = title == null
                if (missing != counted) {
                    counted = missing
                    shown.update { if (missing) it + 1 else it - 1 }
                }
                emit(title ?: server)
            }
        } finally {
            if (counted) shown.update { it - 1 }
        }
    }

    private suspend fun ask(titleId: TitleId): TitleDetail? = try {
        fetch(titleId.value).toTitle()
    } catch (e: CancellationException) {
        throw e
    } catch (
        @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception, // The page stays as it is without the server.
    ) {
        null
    }
}

private fun TitleDetailDTO.toTitle() = TitleDetail(
    summary = TitleSummary(
        id = TitleId(id),
        kind = if (kind == TitleDetailDTO.Kind.SHOW) TitleKind.SHOW else TitleKind.MOVIE,
        name = name.toText(),
        originalTitle = originalTitle,
        year = year,
        poster = images.poster.toText(),
        backdrop = images.backdrop,
        logo = images.logo.toText(),
        availableCount = availableCount,
        slotCount = slotCount,
    ),
    tmdbId = tmdbId,
    imdbId = imdbId,
    overview = overview.toText(),
    tagline = tagline.toText(),
    genres = genres.map { it.toText() },
    runtimeMinutes = runtimeMinutes,
    status = status,
)

private fun ServerText.toText() = LocalizedText(de = de, en = en)
