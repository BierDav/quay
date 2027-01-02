@file:OptIn(OverdubInternalApi::class, OverdubCompilerApi::class)

package quay.ui.shared

import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubCompilerApi
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.OverdubInternalApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

data class PublishedUpdate(val version: String, val commit: String, val file: String)

/**
 * Manual choices live outside Overdub's automatic store. An explicit pin can run an earlier signed
 * update without changing the highest version accepted by automatic updates or their rollback history.
 * No file means automatic, a header alone means bundled, otherwise the signed update follows it.
 */
class UpdateVersions(
    directory: File,
    val bundled: String,
    private val host: OverdubHost,
    private val publicKeys: List<String>,
    private val site: String,
) {
    private val pin = File(directory, "quay-version")
    private val starting = File(directory, "quay-version-starting")
    private val build = "${host.hostId} $bundled"

    @Volatile private var awaitingUi: String? = null
    val selected = MutableStateFlow<String?>(null)
    var initial: String? = null
        private set
    var rolledBack = false
        private set

    /** The update that runs now, or what came with the app. */
    val running: String get() = Overdub.active?.label ?: bundled

    /** Called before the first screen. A failed manual start must leave the bundled app reachable. */
    fun start(withUi: Boolean) {
        initial = try {
            restore(withUi)
        } catch (_: Exception) {
            rolledBack = true
            try {
                save(null)
            } catch (_: IOException) {
                // A full disk must still let the bundled app start.
            }
            bundled
        }
        selected.value = initial
    }

    private fun restore(withUi: Boolean): String? {
        if (!pin.exists()) return null
        val bytes = DataInputStream(pin.inputStream()).use {
            if (it.readUTF() != build) return null
            it.readBytes()
        }
        if (bytes.isEmpty()) return bundled
        val update = Overdub.open(bytes, publicKeys, host)
        check(!starting.exists() || starting.readText() != update.label)
        if (withUi) starting.writeText(update.label) else watchBackgroundStart(update.label)
        Overdub.install(update)
        return update.label
    }

    /** Android can run patched code before the first activity. Only a crash counts while still in the background. */
    private fun watchBackgroundStart(version: String) {
        awaitingUi = version
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                opened()
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
    }

    fun opened() {
        val version = awaitingUi ?: return
        awaitingUi = null
        try {
            starting.writeText(version)
        } catch (_: IOException) {
            // Tracking a failed start is best effort once Android is already running the update.
        }
    }

    fun worked() {
        starting.delete()
    }

    suspend fun available(): List<PublishedUpdate> = withContext(Dispatchers.IO) {
        val catalog = download("versions", 256 * 1024)?.decodeToString().orEmpty()
        catalog.lineSequence().filter { it.isNotBlank() }.map { line ->
            val (version, commit, file) = requireNotNull(ENTRY.matchEntire(line)).destructured
            PublishedUpdate(version, commit, file)
        }.toList().asReversed()
    }

    /** Null follows automatic updates. Verify before replacing the old selection, then again at startup. */
    suspend fun choose(version: String?, updates: List<PublishedUpdate>) = withContext(Dispatchers.IO) {
        val bytes = if (version == null || version == bundled) {
            null
        } else {
            val entry = updates.single { it.version == version }
            val content = checkNotNull(download(entry.file, 64 * 1024 * 1024))
            val update = Overdub.open(content, publicKeys, host)
            check(update.label == version && update.files.none { it.needsDisk })
            content
        }
        // The user may have left Settings while the blocking HTTP request was in flight.
        ensureActive()
        if (version == null) {
            Files.deleteIfExists(pin.toPath())
        } else {
            save(bytes)
        }
        selected.value = version
    }

    private fun save(bytes: ByteArray?) {
        val temp = File.createTempFile("quay-version", ".tmp", pin.parentFile)
        try {
            DataOutputStream(temp.outputStream()).use {
                it.writeUTF(build)
                if (bytes != null) it.write(bytes)
            }
            Files.move(temp.toPath(), pin.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun download(name: String, limit: Int): ByteArray? {
        val connection = URI("$site/${host.hostId}/$name").toURL().openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            val status = connection.responseCode
            if (status == HttpURLConnection.HTTP_NOT_FOUND) return null
            if (status != HttpURLConnection.HTTP_OK) throw IOException("HTTP $status")
            return connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(output.size() + count <= limit)
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        val ENTRY = Regex("""(0\.1\.[0-9]+) ([0-9a-f]{8}) ([0-9a-f]{32}\.ovd)""")
    }
}
