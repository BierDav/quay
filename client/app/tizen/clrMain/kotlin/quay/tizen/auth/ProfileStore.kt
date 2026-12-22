package quay.tizen.auth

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

    /** The profiles kept here; none when there are none yet or the file can't be read as such. */
    fun load(): SavedProfiles = SavedProfiles.decode(if (File.Exists(file)) File.ReadAllText(file) else null)

    /** Keeps [profiles] in place of those kept before. The TV losing power halfway leaves the old ones. */
    fun save(profiles: SavedProfiles) {
        val next = "$file.new"
        File.Delete(next)
        File.WriteAllText(next, "")
        // Before the tokens are in it.
        File.SetUnixFileMode(next, UnixFileMode.UserRead or UnixFileMode.UserWrite)
        val bytes = Encoding.UTF8.GetBytes(profiles.encode())
        val stream = File.OpenWrite(next)
        try {
            stream.Write(bytes, 0, bytes.size)
            stream.Flush(true)
        } finally {
            stream.Dispose()
        }
        File.Move(next, file, true)
    }
}
