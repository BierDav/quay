package quay.tizen.auth

import System.Guid
import System.IO.File
import System.IO.Path
import System.IO.UnixFileMode
import System.Text.Encoding
import quay.data.profiles.SavedProfiles

/**
 * The profiles signed in on this TV with their session tokens, in a file in [dataDirectory], the app's own data folder
 * (Tizen `Application.Current.DirectoryInfo.Data`). Tizen lets no other app read that folder; the file isn't encrypted.
 */
class ProfileStore(dataDirectory: String) {
    private val file = Path.Combine(dataDirectory, "profiles.json")
    private val deviceFile = Path.Combine(dataDirectory, "connect-device")

    /** One random ID for this installation, independent of the profile and the TV's name. */
    internal fun connectDeviceId(): String {
        val saved = runCatching { File.ReadAllText(deviceFile) }.getOrNull()
        if (saved != null && Regex("tizen-[0-9a-f]{32}").matches(saved)) return saved
        val id = "tizen-" + Guid.NewGuid().ToString("N")
        // A full disk must not prevent sign-in. The ID still lasts for this process.
        runCatching { replacePrivately(deviceFile, id) }
        return id
    }

    /** The profiles kept here; none when there are none yet or the file can't be read as such. */
    fun load(): SavedProfiles = SavedProfiles.decode(if (File.Exists(file)) File.ReadAllText(file) else null)

    /** Keeps [profiles] in place of those kept before. The TV losing power halfway leaves the old ones. */
    fun save(profiles: SavedProfiles) = replacePrivately(file, profiles.encode())
}

/** Writes [text] to [file], which only the app may read, in one step: until it is all on disk, the old file stays. */
internal fun replacePrivately(file: String, text: String) {
    val next = "$file.new"
    File.Delete(next)
    File.WriteAllText(next, "")
    // Before anything secret is in it.
    File.SetUnixFileMode(next, UnixFileMode.UserRead or UnixFileMode.UserWrite)
    val bytes = Encoding.UTF8.GetBytes(text)
    val stream = File.OpenWrite(next)
    try {
        stream.Write(bytes, 0, bytes.size)
        stream.Flush(true)
    } finally {
        stream.Dispose()
    }
    File.Move(next, file, true)
}
