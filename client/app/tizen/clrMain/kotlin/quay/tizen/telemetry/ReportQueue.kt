package quay.tizen.telemetry

import System.IO.Directory
import System.IO.File
import System.IO.Path
import System.Threading.Monitor
import quay.tizen.auth.replacePrivately

/** Together with [MAX_REPORT] the most that reports take on the TV: 1.3 MB. */
private const val MAX_REPORTS = 40
private const val MAX_REPORT = 32_768
private const val ERROR = ".error"
private const val OTHER = ".report"

/**
 * Reports that wait to be sent, a file each in [folder]: what ends the app is sent by its next start. The folder is there only
 * while reports are wanted; without it nothing is kept, also of what the TV host writes ([takeHostCrash]).
 */
internal class ReportQueue(private val folder: String) {
    private val lock = Any()
    private var count = 0

    fun open() {
        Directory.CreateDirectory(folder)
    }

    /** Keeps [report]. When there are too many, the oldest goes, errors last. Never fails: it may be called while the app ends. */
    fun add(report: String, error: Boolean) = locked(Unit) {
        if (report.length > MAX_REPORT || !Directory.Exists(folder)) return@locked
        val kept = files()
        if (kept.size >= MAX_REPORTS) File.Delete(kept.firstOrNull { it.endsWith(OTHER) } ?: kept.first())
        val name = System.DateTime.UtcNow.Ticks.toString().padStart(20, '0') + "-" + (++count).toString().padStart(6, '0')
        replacePrivately(Path.Combine(folder, name + if (error) ERROR else OTHER), report)
    }

    /** The files of all reports, the oldest first. */
    fun all(): List<String> = locked(emptyList()) { files() }

    fun read(file: String): String? = locked(null) { if (File.Exists(file)) File.ReadAllText(file) else null }

    fun remove(file: String) = locked(Unit) { File.Delete(file) }

    /** Forgets all reports, and that any are wanted. */
    fun close() = locked(Unit) { if (Directory.Exists(folder)) Directory.Delete(folder, true) }

    /** What the TV host, which has a .NET of its own, wrote when an error ended it: the time, the type, the message and the calls (Crashes.cs). */
    fun takeHostCrash(): List<String>? = locked(null) {
        val file = Path.Combine(folder, "host.crash")
        if (!File.Exists(file)) return@locked null
        // In a variable: DotKt can't use a string right from a call as the CharSequence that lines() takes.
        val text: String = File.ReadAllText(file).take(MAX_REPORT / 2)
        val lines = text.lines()
        File.Delete(file)
        lines.takeIf { it.size >= HOST_LINES }
    }

    private fun files(): List<String> =
        if (Directory.Exists(folder)) Directory.GetFiles(folder).filter { it.endsWith(ERROR) || it.endsWith(OTHER) }.sorted() else emptyList()

    /** What [action] returns, or [otherwise] when the TV's storage fails: Quay works without reports. */
    private fun <T> locked(otherwise: T, action: () -> T): T {
        Monitor.Enter(lock)
        try {
            return action()
        } catch (
            @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
        ) {
            return otherwise
        } finally {
            Monitor.Exit(lock)
        }
    }

    companion object {
        /** The time, the type and the message. */
        const val HOST_LINES = 3
    }
}
