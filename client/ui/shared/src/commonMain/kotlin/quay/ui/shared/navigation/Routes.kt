package quay.ui.shared.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

/**
 * Top-level navigation destinations shared across phone (bottom bar) and
 * wider windows / macOS (navigation rail via Material 3 Adaptive NavigationSuiteScaffold).
 */
enum class TopLevelDestination {
    HOME,
    SEARCH,
    DOWNLOADS,
    ACCOUNT,
}

@Serializable
sealed interface QuayRoute : NavKey {
    @Serializable
    data object Home : QuayRoute

    @Serializable
    data object Search : QuayRoute

    @Serializable
    data object Downloads : QuayRoute

    @Serializable
    data object Account : QuayRoute

    @Serializable
    data object Settings : QuayRoute

    @Serializable
    data class TitleDetail(val titleId: String) : QuayRoute

    @Serializable
    data class CategoryList(val title: String, val source: String) : QuayRoute
}
