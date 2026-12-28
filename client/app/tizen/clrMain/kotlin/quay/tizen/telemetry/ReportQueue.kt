package quay.tizen.telemetry

import System.Convert
import System.IO.Directory
import System.IO.File
import System.IO.Path
import System.Security.Cryptography.SHA256
import System.Text.Encoding
import System.Threading.Monitor
import quay.tizen.auth.replacePrivately

/** Together with [MAX_REPORT] the most that reports take on the TV: 1.3 MB. */
private const val MAX_REPORTS = 40
internal const val MAX_REPORT = 32_768
private const val PROJECT_NAME = 16
private const val PARTIAL = ".new"

/** What a report is about, by the end of its file's name. When there are too many, the first kind goes first. */
internal enum class ReportKind(val ending: String) {
    USAGE(".usage"),
    PLAYBACK(".report"),
    ERROR(".error"),

    /** An error that ended the app, or its start. */
    FATAL(".fatal"),
}

/**
 * Reports to one Sentry project, [dsn], that wait to be sent, a file each: what ends the app is sent by its next start. They are in a
 * folder of their own in [parent], so that no other project ever gets them. There is one only while reports are wanted; without it
 * nothing is kept, also of what the TV host writes ([takeHostCrash]).
 */
internal class ReportQueue(private val parent: String, dsn: String) {
    private val folder =
        Path.Combine(parent, Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(dsn))).take(PROJECT_NAME).lowercase())
    private val lock = Any()
    private var count = 0
    private var closed = false

    /** Makes the folder, and deletes what other projects and a start that ended halfway left. */
    fun open() = locked(Unit) {
        Directory.CreateDirectory(folder)
        for (file in Directory.GetFiles(folder)) if (file.endsWith(PARTIAL)) File.Delete(file)
        for (other in Directory.GetDirectories(parent)) if (Path.GetFileName(other) != Path.GetFileName(folder)) Directory.Delete(other, true)
    }

    /** Keeps [report], and returns whether it did. When there are too many, the oldest of the least important ones goes. */
    fun add(report: String, kind: ReportKind): Boolean = locked(false) {
        if (closed || report.length > MAX_REPORT || !Directory.Exists(folder)) return@locked false
        val kept = files()
        if (kept.size >= MAX_REPORTS) {
            val least = ReportKind.entries.first { of -> kept.any { it.endsWith(of.ending) } }
            if (least > kind) return@locked false
            File.Delete(kept.first { it.endsWith(least.ending) })
        }
        val name = System.DateTime.UtcNow.Ticks.toString().padStart(20, '0') + "-" + (++count).toString().padStart(6, '0') + kind.ending
        val file = Path.Combine(folder, name)
        try {
            replacePrivately(file, report)
        } finally {
            // Only there if that failed, such as on a full disk.
            File.Delete(file + PARTIAL)
        }
        true
    }

    /** The files of all reports, or of one [kind], the oldest first. */
    fun all(kind: ReportKind? = null): List<String> = locked(emptyList()) { files().filter { kind == null || it.endsWith(kind.ending) } }

    fun read(file: String): String? = locked(null) { if (File.Exists(file)) File.ReadAllText(file) else null }

    fun remove(file: String) = locked(Unit) { File.Delete(file) }

    /** Forgets all reports, and that any are wanted. Nothing is added from then on, also if they couldn't be deleted. */
    fun close() = locked(Unit) {
        closed = true
        forget(parent)
    }

    /**
     * Gives [keep] what the TV host, which has a .NET of its own, wrote when an error ended it: the time, the type, the message and the
     * calls (Crashes.cs), a line each. The last ones may be missing. It stays for the next start if [keep] returns false.
     */
    fun takeHostCrash(keep: (List<String>) -> Boolean) = locked(Unit) {
        val file = Path.Combine(folder, "host.crash")
        if (closed || !File.Exists(file)) return@locked
        // In a variable: DotKt can't use a string right from a call as the CharSequence that lines() takes.
        val text: String = File.ReadAllText(file).take(MAX_REPORT)
        val lines = text.lines()
        val usable = lines.size > 1 && lines[1].isNotBlank()
        if (!usable || keep(lines)) File.Delete(file)
    }

    private fun files(): List<String> =
        if (Directory.Exists(folder)) {
            Directory.GetFiles(folder).filter { file -> ReportKind.entries.any { file.endsWith(it.ending) } }.sorted()
        } else {
            emptyList()
        }

    /** What [action] returns, or [otherwise] when the TV's storage fails: Quay works without reports, and may be about to end. */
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
        /** Deletes the reports to all projects in [parent]. */
        fun forget(parent: String) {
            if (Directory.Exists(parent)) Directory.Delete(parent, true)
        }
    }
}
