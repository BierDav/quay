package quay.data.profiles

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SavedProfilesTest {
    private val alex = SavedProfile("https://quay.example", "p-1", "Alex", "token-1")
    private val sam = SavedProfile("https://quay.example", "p-2", "Sam", "token-2")

    @Test
    fun `one profile opens by itself, several ask, none asks to sign in`() {
        assertNull(SavedProfiles().atStartup())
        assertEquals(alex, SavedProfiles().signedIn(alex).atStartup())
        assertNull(SavedProfiles().signedIn(alex).signedIn(sam).atStartup())
    }

    @Test
    fun `the default profile opens by itself among several, until it signs out or none is`() {
        val profiles = SavedProfiles().signedIn(alex).signedIn(sam).withDefault(alex)
        assertEquals(alex, profiles.atStartup())
        assertEquals(profiles, SavedProfiles.decode(profiles.encode()))
        // Opening or signing in another, or signing in again, keeps it.
        val third = SavedProfile("https://other.example", "p-1", "Kim", "token-3")
        val again = alex.copy(token = "token-4")
        assertEquals(again, profiles.using(sam).signedIn(third).signedIn(again).atStartup())
        assertNull(profiles.signedIn(third).signedOut(alex).atStartup())
        assertNull(profiles.withDefault(null).atStartup())
    }

    @Test
    fun `signing in again replaces that profile's session only`() {
        val again = alex.copy(token = "token-3", name = "Alex B")
        val profiles = SavedProfiles().signedIn(alex).signedIn(sam).signedIn(again)
        assertEquals(listOf(again, sam), profiles.profiles)
        assertEquals("p-1", profiles.last)
        // The same profile ID on another server is another profile.
        val elsewhere = alex.copy(server = "https://other.example")
        assertEquals(3, profiles.signedIn(elsewhere).profiles.size)
    }

    @Test
    fun `signing out forgets only that profile`() {
        val profiles = SavedProfiles().signedIn(alex).signedIn(sam).signedOut(sam)
        assertEquals(listOf(alex), profiles.profiles)
        assertNull(profiles.last)
        assertEquals(alex, profiles.atStartup())
    }

    @Test
    fun `what is kept reads back, and nothing readable is no profiles`() {
        val profiles = SavedProfiles().signedIn(alex).signedIn(sam).using(alex)
        assertEquals(profiles, SavedProfiles.decode(profiles.encode()))
        assertEquals(alex, profiles.find("https://quay.example", "p-1"))
        assertEquals(SavedProfiles(), SavedProfiles.decode(null))
        assertEquals(SavedProfiles(), SavedProfiles.decode("{not json"))
    }

    @Test
    fun `a photo is kept with its own session only, and profiles from before photos still read`() {
        val before = """{"profiles":[
            {"server":"https://quay.example","profileId":"p-1","name":"Alex","token":"token-1"}
        ]}"""
        val profiles = SavedProfiles.decode(before)
        assertEquals(listOf(alex), profiles.profiles)
        val photo = SavedAvatar("https://id.example/alex.png", "hash")
        val kept = profiles.signedIn(sam).withAvatar(alex, photo)
        assertEquals(listOf(alex.copy(avatar = photo), sam), kept.profiles)
        assertEquals(kept, SavedProfiles.decode(kept.encode()))
        // An answer to a session that was replaced meanwhile is dropped.
        assertEquals(kept, kept.withAvatar(sam.copy(token = "old"), photo))
    }
}
