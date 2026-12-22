package quay.tizen

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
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
    override fun watchLibrary(): Flow<List<TitleSummary>> = local.watchLibrary()

    override fun watchTitle(titleId: TitleId): Flow<TitleDetail?> = flow {
        var server: TitleDetail? = null
        var asked = false
        emitAll(
            local.watchTitle(titleId).map { title ->
                if (title == null && !asked) {
                    asked = true
                    server = ask(titleId)
                }
                val known: TitleDetail? = title ?: server
                known
            },
        )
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
