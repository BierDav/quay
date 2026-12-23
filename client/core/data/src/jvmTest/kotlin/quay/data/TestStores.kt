package quay.data

import com.powersync.DatabaseDriverFactory
import com.powersync.PersistentConnectionFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import java.nio.file.Files
import java.nio.file.Path

internal val TEST_PROFILE = ProfileId("01950000-0000-7000-8000-000000000002")

/** Runs [block] with an empty folder that is gone afterwards. */
internal fun withTempDir(block: suspend CoroutineScope.(Path) -> Unit) = runBlocking {
    val dir = Files.createTempDirectory("quay-test-")
    try {
        block(dir)
    } finally {
        dir.toFile().deleteRecursively()
    }
}

/** Opens [profileId]'s database in [dir] as the signed-out app does, and closes it after [block]. */
internal suspend fun <T> withStore(
    dir: Path,
    profileId: ProfileId = TEST_PROFILE,
    connections: PersistentConnectionFactory = DatabaseDriverFactory(),
    block: suspend (ProfileSyncStore) -> T,
): T {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val store = ProfileSyncStore.openLocal(
        profileId = profileId,
        connectionFactory = connections,
        scope = scope,
        options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
    )
    try {
        return block(store)
    } finally {
        store.close()
        scope.cancel()
    }
}

/** As [withStore], in a new folder. */
internal fun withNewStore(
    profileId: ProfileId = TEST_PROFILE,
    block: suspend CoroutineScope.(ProfileSyncStore) -> Unit,
) = withTempDir { dir -> withStore(dir, profileId) { block(it) } }
