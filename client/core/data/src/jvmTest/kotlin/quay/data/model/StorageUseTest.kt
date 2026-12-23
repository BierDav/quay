package quay.data.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StorageUseTest {
    private fun video(
        storage: VideoStorage?,
        uploaded: Long = 1_000,
        seconds: Double? = 100.0,
        season: Int? = null,
    ) = StoredVideo(season, null, emptyList(), emptyList(), storage, uploaded, seconds)

    @Test
    fun addsUpWhatTheServerCounted() {
        val use = StorageUse.of(
            listOf(
                video(VideoStorage(video = 300, small = 100, stereo = 50), season = 2),
                video(VideoStorage(video = 200, surround = 50), season = 1),
                // Uploaded just now: neither its size nor its upload counts yet.
                video(null, uploaded = 9_000, season = 1),
            ),
        )!!
        assertEquals(VideoStorage(video = 500, small = 100, stereo = 50, surround = 50), use.parts)
        assertEquals(700, use.total)
        assertEquals(2, use.videos)
        assertEquals(0.65f, use.saved!!, 0.001f)
        assertEquals(20, use.pictureBitrate)
        assertEquals(12_600, use.bytesPerHour)
        assertEquals(listOf(1 to 250L, 2 to 450L), use.seasons)
    }

    @Test
    fun claimsNothingItDoesNotKnow() {
        assertNull(StorageUse.of(emptyList()))
        assertNull(StorageUse.of(listOf(video(null))))
        val use = StorageUse.of(listOf(video(VideoStorage(video = 2_000), seconds = null)))!!
        assertNull(use.saved, "it takes more than the upload")
        assertNull(use.pictureBitrate)
        assertNull(use.bytesPerHour)
        assertEquals(emptyList(), use.seasons)
    }

    @Test
    fun namesEachLanguageOnceWithItsBestSound() {
        val tracks = listOf(
            Track("eng", codec = "aac", channels = 2, group = "stereo"),
            Track("deu", codec = "aac", channels = 2, group = "stereo"),
            Track("eng", codec = "eac3", channels = 6, group = Track.SURROUND, atmos = true),
        )
        assertEquals(mapOf("eng" to SurroundSound(6, atmos = true), "deu" to null), soundByLanguage(tracks))
    }
}
