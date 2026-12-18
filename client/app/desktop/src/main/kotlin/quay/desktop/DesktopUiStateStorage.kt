package quay.desktop

import quay.ui.shared.restore.UiStateStorage
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Each profile's saved UI as a file of its own in Application Support, beside the profiles' databases. Written
 * whole to a temporary file and moved over the old one, so a kill mid-write leaves the last state intact.
 */
internal class DesktopUiStateStorage(
    private val directory: File = File(System.getProperty("user.home"), "Library/Application Support/Quay/ui-state"),
) : UiStateStorage {
    private val lock = Any()

    override fun read(profileId: String): String? = synchronized(lock) {
        file(profileId).takeIf { it.isFile }?.readText()
    }

    override fun write(profileId: String, value: String) {
        synchronized(lock) {
            directory.mkdirs()
            val target = file(profileId)
            val temporary = File(directory, "${target.name}.tmp")
            temporary.writeText(value)
            Files.move(
                temporary.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }
    }

    /** Profile IDs are UUIDs; anything else is kept to the characters a file name may safely hold. */
    private fun file(profileId: String) = File(directory, profileId.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".json")
}
