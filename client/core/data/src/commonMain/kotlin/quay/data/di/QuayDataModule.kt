package quay.data.di

import org.koin.core.module.Module
import org.koin.dsl.module
import quay.data.repository.LibraryRepository
import quay.data.repository.OfflineFirstLibraryRepository
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.repository.ProgressRepository

/**
 * Profile-scoped data layer bindings. Keeps `QuayDatabase` encapsulated inside `:core:data`
 * so UI modules depend only on [LibraryRepository], [ProgressRepository], and [ProfileSession].
 */
fun quayDataModule(): Module = module {
    scope<ProfileSession> {
        scoped<LibraryRepository> {
            val session = requireNotNull(getSource<ProfileSession>()) {
                "ProfileSession scope must be created with a ProfileSession source"
            }
            OfflineFirstLibraryRepository(session.database)
        }
        scoped<ProgressRepository> {
            val session = requireNotNull(getSource<ProfileSession>()) {
                "ProfileSession scope must be created with a ProfileSession source"
            }
            OfflineFirstProgressRepository(session.database)
        }
    }
}
