package quay.data.profiles

import app.cash.turbine.test
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.flow.first
import quay.data.TEST_PROFILE
import quay.data.sync.ProfileSyncStore
import quay.data.withStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A profile's settings, autoplay and the skip tools: read from its synced row, changed through the server. */
class ProfileSettingTest {
    private val requests = CopyOnWriteArrayList<String>()
    private val answer = AtomicReference(HttpStatusCode.NoContent)
    private var revision = 0

    @Test
    fun `it is on until the profile's synced row turns it off`() = withStore { store ->
        assertTrue(store.autoplayNext.enabled.first(), "no profile row yet")
        store.sync(null)
        assertTrue(store.autoplayNext.enabled.first(), "a row from a server without the setting")
        store.sync(false)
        assertFalse(store.autoplayNext.enabled.first())
    }

    @Test
    fun `an open player follows a choice made here, then one from another device`() = withStore { store ->
        store.sync(true)
        store.autoplayNext.enabled.test {
            assertTrue(awaitItem())
            assertTrue(store.autoplayNext.set(false))
            assertFalse(awaitItem(), "at once, before sync brings it back")
            assertEquals(listOf("PUT /v1/me/settings {\"autoplayNext\":false}"), requests)
            store.sync(false)
            store.sync(true)
            assertTrue(awaitItem())
        }
    }

    @Test
    fun `a choice gives way to a later one that synced while no player was open`() = withStore { store ->
        store.sync(false)
        store.autoplayNext.set(true)
        assertTrue(store.autoplayNext.enabled.first())
        // Sync catches up with this choice and another device's later one together.
        store.sync(false)
        assertFalse(store.autoplayNext.enabled.first())
    }

    @Test
    fun `a choice the server did not take holds on this device`() = withStore { store ->
        answer.set(HttpStatusCode.ServiceUnavailable)
        assertFalse(store.autoplayNext.set(false))
        assertFalse(store.autoplayNext.enabled.first())
    }

    @Test
    fun `the skip tools are off until turned on, on their own`() = withStore { store ->
        assertFalse(store.skipTools.enabled.first(), "no profile row yet")
        store.sync(false)
        assertFalse(store.skipTools.enabled.first(), "a row from a server without the setting")
        assertTrue(store.skipTools.set(true))
        assertTrue(store.skipTools.enabled.first())
        assertFalse(store.autoplayNext.enabled.first(), "autoplay stays as it was")
        assertEquals(listOf("PUT /v1/me/settings {\"skipTools\":true}"), requests)
        store.powerSync.execute("UPDATE profiles SET skip_tools = 0, updated_at = '2026-12-23 02:00:00+00'")
        assertFalse(store.skipTools.enabled.first(), "another device turned them off again")
    }

    @Test
    fun `usage data is shared until turned off, but not before the profile is known`() = withStore { store ->
        assertFalse(store.shareUsage.enabled.first(), "no profile row yet")
        store.sync(true)
        assertFalse(store.shareUsage.enabled.first(), "a row synced before there was the setting")
        store.syncShare(true)
        assertTrue(store.shareUsage.enabled.first())
        store.syncShare(false)
        assertFalse(store.shareUsage.enabled.first())
    }

    @Test
    fun `turning usage data off holds until sync has it, whatever else changes`() = withStore { store ->
        store.syncShare(true)
        store.shareUsage.enabled.test {
            assertTrue(awaitItem())
            answer.set(HttpStatusCode.ServiceUnavailable)
            assertFalse(store.shareUsage.set(false))
            assertFalse(awaitItem())
            assertEquals(listOf("PUT /v1/me/settings {\"shareUsage\":false}"), requests)
            store.syncShare(true)
            assertFalse(store.shareUsage.enabled.first(), "another setting's change synced")
            store.syncShare(false)
            assertFalse(store.shareUsage.enabled.first())
            store.syncShare(true)
            assertTrue(awaitItem(), "turned on again on another device")
        }
    }

    private suspend fun ProfileSyncStore.syncShare(on: Boolean) {
        powerSync.execute(
            "INSERT OR REPLACE INTO profiles (id, username, share_usage, updated_at) VALUES (?, 'ada', ?, ?)",
            listOf(TEST_PROFILE.value, if (on) 1L else 0L, "2026-12-23 01:00:0${revision++}+00"),
        )
    }

    /** Brings the profile's row as sync does, at a new revision; null is a server that has no such setting. */
    private suspend fun ProfileSyncStore.sync(autoplay: Boolean?) {
        powerSync.execute(
            "INSERT OR REPLACE INTO profiles (id, username, autoplay_next, updated_at) VALUES (?, 'ada', ?, ?)",
            listOf(TEST_PROFILE.value, autoplay?.let { if (it) 1L else 0L }, "2026-12-23 01:00:0${revision++}+00"),
        )
    }

    private fun withStore(block: suspend (ProfileSyncStore) -> Unit) = withStore(
        server = { request ->
            requests += "${request.method.value} ${request.url.encodedPath} ${(request.body as TextContent).text}"
            respond("", answer.get())
        },
        block,
    )
}
