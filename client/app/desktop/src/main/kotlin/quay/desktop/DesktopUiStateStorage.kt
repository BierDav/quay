package quay.desktop

import quay.ui.shared.restore.UiStateStorage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Each profile's saved UI as a file of its own in Application Support, beside the profiles' databases. Each write
 * goes whole to a temporary file of its own and is then moved over the old one, so a kill mid-write leaves the last
 * state intact. Only the move is serialized, and a write numbered before one already moved in is dropped: a save
 * on the main thread that overlaps the shutdown hook's never replaces what the hook wrote.
 */
internal class DesktopUiStateStorage(
    private val directory: File = File(System.getProperty("user.home"), "Library/Application Support/Quay/ui-state"),
    /** How long a write waits for another one's move; the shutdown hook must not hang on it. */
    private val lockTimeoutMs: Long = LOCK_TIMEOUT_MS,
) : UiStateStorage {
    private val lock = ReentrantLock()
    private val moved = mutableMapOf<String, Long>()

    override fun read(key: String): String? = file(key).takeIf { it.isFile }?.readText()

    override fun write(key: String, value: String, sequence: Long) {
        directory.mkdirs()
        val target = file(key)
        val temporary = File(directory, "${target.name}.$sequence.tmp")
        temporary.writeText(value)
        try {
            if (!lock.tryLock(lockTimeoutMs, TimeUnit.MILLISECONDS)) throw IOException("Another save holds $target")
            try {
                if (sequence <= (moved[key] ?: Long.MIN_VALUE)) return
                Files.move(
                    temporary.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
                moved[key] = sequence
            } finally {
                lock.unlock()
            }
        } finally {
            temporary.delete()
        }
    }

    /** Keys hold the server and the profile ID; anything but the characters a file name may safely hold is replaced. */
    private fun file(key: String) = File(directory, key.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".json")

    private companion object {
        const val LOCK_TIMEOUT_MS = 500L
    }
}
