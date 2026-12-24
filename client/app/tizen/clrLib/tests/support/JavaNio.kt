/** As much of java.nio.file as Quay's data tests use, over System.IO. */
package java.nio.file

class Path(private val value: String) {
    val fileName: Path get() = Path(checkNotNull(System.IO.Path.GetFileName(value)))
    fun resolve(other: String) = Path(System.IO.Path.Combine(value, other))
    fun resolve(other: Path) = resolve(other.value)
    override fun toString() = value
    override fun equals(other: Any?) = other is Path && other.value == value
    override fun hashCode() = value.hashCode()
    fun toFile() = this
    fun deleteRecursively() = System.IO.Directory.Delete(value, true)
}

class PathStream(private val paths: List<Path>) {
    fun <T> map(transform: (Path) -> T): List<T> = paths.map(transform)
    fun forEach(action: (Path) -> Unit) { for (path in paths) action(path) }
    fun <T> use(block: (PathStream) -> T): T = block(this)
}

object Files {
    fun createTempDirectory(prefix: String) = Path(System.IO.Directory.CreateTempSubdirectory(prefix).FullName)
    fun copy(from: Path, to: Path) = System.IO.File.Copy(from.toString(), to.toString())
    fun deleteIfExists(path: Path) = System.IO.File.Delete(path.toString())
    fun list(dir: Path): PathStream {
        val found = mutableListOf<Path>()
        for (path in System.IO.Directory.GetFileSystemEntries(dir.toString())) found.add(Path(checkNotNull(path)))
        return PathStream(found)
    }
}

/** The folder that a release's database is unpacked into; .NET reads the archive itself. */
internal fun unzip(name: String, into: Path) =
    System.IO.Compression.ZipFile.ExtractToDirectory(System.IO.Path.Combine(System.AppContext.BaseDirectory, name), into.toString())
