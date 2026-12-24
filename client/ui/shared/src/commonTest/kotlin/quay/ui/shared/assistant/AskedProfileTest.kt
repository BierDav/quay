package quay.ui.shared.assistant

import kotlinx.coroutines.test.runTest
import quay.api.generated.models.ConnectDevice
import quay.api.generated.models.ConnectPlayback
import quay.ui.shared.connect.WatchPlace
import quay.ui.shared.connect.WatchPlaceKind
import quay.ui.shared.screens.ProfileChoice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/** Whom an assistant's request is for, among the profiles signed in on a phone. */
class AskedProfileTest {
    private val ada = ProfileChoice("ada", "Ada", "https://quay.example")
    private val bea = ProfileChoice("bea", "Bea Maria", "https://quay.example")
    private val cem = ProfileChoice("cem", "Cem", "https://quay.example")

    /** Whose places were asked for, in this order. */
    private val lookedAt = mutableListOf<String>()

    private fun tv(name: String, reachable: Boolean = true, plays: String? = null) = WatchPlace(
        id = name.lowercase(),
        name = name,
        kind = WatchPlaceKind.TV,
        device = ConnectDevice(
            active = false,
            canPlay = true,
            connectedAt = Instant.DISTANT_PAST,
            id = name.lowercase(),
            kind = ConnectDevice.Kind.TV,
            name = name,
            updatedAt = Instant.DISTANT_PAST,
            playback = plays?.let {
                ConnectPlayback(
                    durationSeconds = 6180.0,
                    paused = false,
                    positionSeconds = 1.0,
                    title = it,
                    titleId = it,
                    videoId = it,
                )
            },
        ).takeIf { reachable },
    )

    private suspend fun List<ProfileChoice>.asked(
        name: String? = null,
        device: String? = null,
        open: ProfileChoice? = null,
        places: Map<ProfileChoice, List<WatchPlace>> = emptyMap(),
        failed: Set<ProfileChoice> = emptySet(),
    ): AskedProfile {
        lookedAt.clear()
        return askedFor(name, device, open?.id) {
            lookedAt += it.id
            ProfilePlaces(places[it].orEmpty(), asOfNow = it !in failed)
        }
    }

    @Test
    fun `without a name it is the open profile then the default then the only one`() = runTest {
        val default = bea.copy(default = true)

        assertEquals(AskedProfile.One(ada), listOf(ada, default, cem).asked(open = ada))
        assertEquals(AskedProfile.One(default), listOf(ada, default, cem).asked(), "the picker shows")
        assertEquals(AskedProfile.One(ada), listOf(ada).asked())
        assertEquals(AskedProfile.NotChosen, listOf(ada, bea).asked())
    }

    @Test
    fun `a profile that is named counts, whatever is open or has the device`() = runTest {
        val all = listOf(ada.copy(default = true), bea)
        val places = mapOf(ada to listOf(tv("Bedroom TV")))

        assertEquals(AskedProfile.One(bea), all.asked("Bea Maria", "Bedroom TV", open = ada, places = places))
        assertEquals(emptyList(), lookedAt, "nobody's devices are looked at")
    }

    @Test
    fun `a profile's name is matched forgivingly, and never guessed`() = runTest {
        val all = listOf(ada, bea, ProfileChoice("bea2", "Bea Sophie", "https://quay.example"))

        for (words in listOf("ada", " ADA ", "Ada's profile", "Adas Profil", "my profile Ada")) {
            assertEquals(AskedProfile.One(ada), all.asked(words), words)
        }
        assertEquals(AskedProfile.One(bea), all.asked("maria"))
        assertEquals(AskedProfile.SeveralProfiles(all.drop(1)), all.asked("Bea"))
        for (words in listOf("Cem", "", "profile", "Adam")) {
            assertEquals(AskedProfile.NoSuchProfile, all.asked(words), words)
        }
    }

    @Test
    fun `a device the usual profile can reach is its own, without a look at the others`() = runTest {
        val places = mapOf(ada to listOf(tv("Bedroom TV")), bea to listOf(tv("Bedroom TV")))

        assertEquals(AskedProfile.One(ada), listOf(ada, bea).asked(device = "bedroom", open = ada, places = places))
        assertEquals(listOf("ada"), lookedAt)
    }

    @Test
    fun `a device only one other profile has is used as that profile, without asking`() = runTest {
        val all = listOf(ada, bea, cem)
        val places = mapOf(ada to listOf(tv("Bedroom TV")), cem to listOf(tv("Kitchen TV")))

        assertEquals(AskedProfile.One(cem), all.asked(device = "kitchen", open = ada, places = places))
        assertEquals(AskedProfile.One(cem), all.asked(device = "Kitchen TV", places = places), "and with none open")
    }

    @Test
    fun `a television now signed in as another profile is that one's`() = runTest {
        val places = mapOf(ada to listOf(tv("Bedroom TV", reachable = false)), bea to listOf(tv("Bedroom TV")))

        assertEquals(AskedProfile.One(bea), listOf(ada, bea).asked(device = "TV", open = ada, places = places))
    }

    @Test
    fun `another profile's television is not taken for the usual profile's own, which is off`() = runTest {
        val places = mapOf(ada to listOf(tv("Bedroom TV", reachable = false)), bea to listOf(tv("Kitchen TV")))
        val all = listOf(ada, bea)

        assertEquals(AskedProfile.One(ada), all.asked(device = "television", open = ada, places = places))
        assertEquals(AskedProfile.One(bea), all.asked(device = "kitchen", open = ada, places = places), "by its name")
    }

    @Test
    fun `a device that only another profile has by that very name is that one's`() = runTest {
        val all = listOf(ada, bea)
        val hers = mapOf(bea to listOf(tv("Living Room TV")))
        val airPlay = tv("Living Room", reachable = false).copy(kind = WatchPlaceKind.AIRPLAY)
        val sameName = airPlay.copy(name = "Living Room TV")
        val mac = tv("Living Room Mac", reachable = false).copy(kind = WatchPlaceKind.COMPUTER)

        for (own in listOf(airPlay, sameName)) {
            val places = hers + (ada to listOf(own))
            assertEquals(AskedProfile.One(bea), all.asked(device = "the living room TV", open = ada, places = places))
            assertEquals(AskedProfile.One(ada), all.asked(device = "television", open = ada, places = places))
        }
        assertEquals(
            AskedProfile.One(bea),
            all.asked(
                device = "Living Room",
                open = ada,
                places = mapOf(ada to listOf(mac), bea to listOf(tv("Living Room"))),
            ),
        )
    }

    @Test
    fun `another profile's device whose name is only what it is does not count as named`() = runTest {
        val places = mapOf(ada to listOf(tv("Bedroom TV", reachable = false)), bea to listOf(tv("TV")))

        assertEquals(AskedProfile.One(ada), listOf(ada, bea).asked(device = "TV", open = ada, places = places))
    }

    @Test
    fun `another profile's browser is never taken for the usual profile's own of the same name`() = runTest {
        fun chrome(id: String, reachable: Boolean) =
            tv("Chrome on Mac", reachable).copy(id = id, kind = WatchPlaceKind.BROWSER)
        val places = mapOf(ada to listOf(chrome("a", reachable = false)), bea to listOf(chrome("b", reachable = true)))

        for (device in listOf("browser", "Chrome on Mac")) {
            assertEquals(AskedProfile.One(ada), listOf(ada, bea).asked(device = device, open = ada, places = places))
        }
    }

    @Test
    fun `a television set up again as another profile is that one's`() = runTest {
        val again = tv("Bedroom TV").copy(id = "new")
        val places = mapOf(ada to listOf(tv("Bedroom TV", reachable = false)), bea to listOf(tv("Kitchen TV"), again))

        assertEquals(AskedProfile.One(bea), listOf(ada, bea).asked(device = "TV", open = ada, places = places))
    }

    @Test
    fun `a request stays with the usual profile while its devices are unknown`() = runTest {
        val places = mapOf(bea to listOf(tv("Kitchen TV")))
        val all = listOf(ada, bea)

        assertEquals(
            AskedProfile.One(ada),
            all.asked(device = "kitchen", open = ada, places = places, failed = setOf(ada)),
        )
        assertEquals(
            AskedProfile.One(bea),
            all.asked(device = "kitchen", open = ada, places = places, failed = setOf(bea)),
            "another's, as it was known before",
        )
    }

    @Test
    fun `a device several other profiles have is asked about`() = runTest {
        val all = listOf(ada, bea, cem)
        val places = mapOf(bea to listOf(tv("Kitchen TV")), cem to listOf(tv("Kitchen TV")))

        assertEquals(
            AskedProfile.SeveralOwners(listOf(bea, cem)),
            all.asked(device = "kitchen", open = ada, places = places),
        )
    }

    @Test
    fun `a device nobody can reach stays with the usual profile if it knows it`() = runTest {
        val off = listOf(tv("Bedroom TV", reachable = false))

        assertEquals(
            AskedProfile.One(ada),
            listOf(ada, bea).asked(device = "bedroom", open = ada, places = mapOf(ada to off, bea to off)),
        )
        assertEquals(
            AskedProfile.One(bea),
            listOf(ada, bea).asked(device = "bedroom", open = ada, places = mapOf(bea to off)),
            "or else the one that does",
        )
    }

    @Test
    fun `a device nobody has is told with those there are`() = runTest {
        val places = mapOf(ada to listOf(tv("Bedroom TV")), bea to listOf(tv("Kitchen TV")))

        assertEquals(
            AskedProfile.NoSuchDevice(places.values.flatten()),
            listOf(ada, bea).asked(device = "garage", open = ada, places = places),
        )
    }

    @Test
    fun `profiles of the same name are numbered, and one signed in at two addresses is there once`() {
        val otherAda = ProfileChoice("ada2", "ada", "https://quay.example")
        val again = ada.copy(server = "https://other.example", default = true)

        assertEquals(
            listOf("Ada (1)" to true, "ada (2)" to false, "Cem" to false),
            listOf(ada, otherAda, cem, again).nameable().map { it.name to it.default },
        )
    }

    @Test
    fun `a device several profiles share is listed once, with those who can use it now`() {
        val shared = mapOf(
            ada to listOf(tv("Bedroom TV", reachable = false), tv("Attic TV", reachable = false), tv("Kitchen TV")),
            bea to listOf(tv("Attic TV", reachable = false), tv("Bedroom TV")),
            cem to listOf(tv("Kitchen TV", plays = "Home Alone")),
        ).shared()

        assertEquals(
            listOf("Bedroom TV" to listOf(bea), "Kitchen TV" to listOf(ada, cem), "Attic TV" to listOf(ada, bea)),
            shared.map { it.place.name to it.profiles },
        )
        assertEquals("Home Alone", shared[1].place.playback?.title)
    }
}
