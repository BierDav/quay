package quay.ui.shared.di

import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module
import quay.data.di.ProfileSession
import quay.data.di.quayDataModule
import quay.ui.shared.home.HomeViewModel

/**
 * Shared Koin dependency modules for profile-scoped data repositories and ViewModels.
 * Platform entry points open a Koin [ProfileSession] scope per active signed-in profile.
 */
fun quaySharedModules(): List<Module> = listOf(
    quayDataModule(),
    module {
        scope<ProfileSession> {
            viewModelOf(::HomeViewModel)
        }
    },
)
