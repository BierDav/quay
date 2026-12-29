package quay.telemetry

import io.sentry.IScopes
import io.sentry.SentryEvent
import io.sentry.SentryLevel
import io.sentry.protocol.Mechanism
import io.sentry.protocol.SentryException
import io.sentry.protocol.SentryStackFrame
import io.sentry.protocol.SentryStackTrace
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.IOException
import java.util.Date
import java.util.prefs.Preferences

/**
 * Reports crashes in native code, such as in Skia or Quay's own Objective-C. They end the JVM on the spot, so Sentry's
 * SDK never hears of them, but the next start finds what is left of them: a log of the JVM (`hs_err_pid….log`) in
 * [directory], or, for what the JVM doesn't notice either, such as an Objective-C exception, only macOS's own report
 * in [reports]. Of each only what crashed and the stack is sent: the rest quotes memory and the environment.
 */
internal class CrashLogs(
    private val preferences: Preferences,
    private val directory: File = File(System.getProperty("java.io.tmpdir")),
    private val reports: File = File(System.getProperty("user.home"), "Library/Logs/DiagnosticReports"),
) {
    /** Reports the crashes since the last call, the newest [MAX_REPORTS] of the past week at most. */
    fun report(scopes: IScopes, nowMs: Long = System.currentTimeMillis()) {
        val since = maxOf(preferences.getLong(REPORTED, 0), nowMs - MAX_AGE_MS)
        val found = (directory.files(LOG_NAME) + reports.files(REPORT_NAME))
            .filter { it.lastModified() > since }
            .sortedBy { it.lastModified() }
        for ((file, crash) in found.mapNotNull { file -> read(file)?.let { file to it } }.takeLast(MAX_REPORTS)) {
            scopes.captureEvent(crash.event(Date(file.lastModified())))
        }
        found.lastOrNull()?.let { preferences.putLong(REPORTED, it.lastModified()) }
    }

    private fun read(file: File): NativeCrash? = try {
        if (LOG_NAME.matches(file.name)) {
            parseCrashLog(file.readText())
        } else {
            // macOS also reports the crashes the JVM logged.
            parseCrashReport(file.readText())?.takeUnless { File(directory, "hs_err_pid${it.pid}.log").exists() }
        }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        // Not the JSON it was: macOS changes it at times.
        null
    }

    private fun File.files(name: Regex) = listFiles { file -> name.matches(file.name) }.orEmpty().asList()

    private companion object {
        const val REPORTED = "crashes_reported"
        const val MAX_REPORTS = 5
        const val MAX_AGE_MS = 7 * 24 * 60 * 60 * 1_000L
        val LOG_NAME = Regex("""hs_err_pid\d+\.log""")
        val REPORT_NAME = Regex("""Quay-.+\.ips""")
    }
}

/** A crash of Quay: its [signal], the [version] that crashed and its stack, innermost first. */
internal class NativeCrash(
    val signal: String,
    val version: String?,
    val frames: List<Frame>,
    /** The process that crashed, as macOS's report names it. */
    val pid: Long? = null,
) {
    /** [owner] is a frame's class, or its library in [native] code. */
    data class Frame(val owner: String?, val function: String, val native: Boolean)

    fun event(at: Date) = SentryEvent(at).apply {
        level = SentryLevel.FATAL
        platform = "java"
        version?.let { release = "quay@$it" }
        exceptions = listOf(
            SentryException().apply {
                type = signal
                value = frames.firstOrNull()?.let { "Crashed in ${it.function}" }
                mechanism = Mechanism().apply {
                    type = "native"
                    isHandled = false
                }
                // Sentry wants the innermost frame last.
                stacktrace = SentryStackTrace(
                    frames.asReversed().map { frame ->
                        SentryStackFrame().apply {
                            function = frame.function
                            if (frame.native) `package` = frame.owner else module = frame.owner
                            isNative = frame.native
                            isInApp = frame.owner.orEmpty().startsWith("quay")
                        }
                    },
                )
            },
        )
    }
}

/** What [text], a crash log of the JVM, says of a crash of Quay; null for another program's. */
internal fun parseCrashLog(text: String): NativeCrash? {
    if (QUAY !in text) return null
    val signal = SIGNAL.find(text)?.groupValues?.get(1) ?: return null
    val frames = text.substringAfter("\nNative frames:", "").lineSequence().drop(1)
        // The Kotlin ones follow once more on their own.
        .takeWhile { it.isNotBlank() && !it.startsWith("Java frames:") }
    return NativeCrash(
        signal = signal,
        version = VERSION.find(text)?.groupValues?.get(1),
        frames = frames.mapNotNull(::parseFrame).take(MAX_FRAMES).toList(),
    )
}

/**
 * What [text], a crash report of macOS, says of a crash of Quay; null for another program's. The report is two JSON
 * objects, the first on a line of its own. An exception's own stack counts, not that of the abort that followed it.
 */
internal fun parseCrashReport(text: String): NativeCrash? {
    val header = Json.decodeFromString<JsonObject>(text.substringBefore('\n'))
    if (header.string("bundleID") != BUNDLE) return null
    val report = Json.decodeFromString<JsonObject>(text.substringAfter('\n'))
    val images = report.objects("usedImages").map { it.string("name") }
    val thrown = report.objects("lastExceptionBacktrace")
    val stack = thrown.ifEmpty {
        report.objects("threads").firstOrNull { it.string("triggered") == "true" }?.objects("frames").orEmpty()
    }
    return NativeCrash(
        signal = when {
            thrown.isNotEmpty() -> "Objective-C exception"
            else -> (report["exception"] as? JsonObject)?.string("signal") ?: "Crash"
        },
        version = header.string("app_version")?.ifBlank { null },
        frames = stack.take(MAX_FRAMES).map { frame ->
            NativeCrash.Frame(
                owner = frame.string("imageIndex")?.toIntOrNull()?.let(images::getOrNull)?.replace(UNPACKED, "$1"),
                function = frame.string("symbol") ?: "unknown",
                native = true,
            )
        },
        pid = report.string("pid")?.toLongOrNull(),
    )
}

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

private fun JsonObject.objects(key: String): List<JsonObject> =
    (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

private fun parseFrame(line: String): NativeCrash.Frame? {
    NATIVE_FRAME.find(line)?.let { match ->
        val (library, symbol) = match.destructured
        // Quay's library is unpacked under a new name at every start.
        val name = library.replace(UNPACKED, "$1")
        return NativeCrash.Frame(name, symbol.ifBlank { "unknown" }, native = true)
    }
    val (method) = JAVA_FRAME.find(line)?.destructured ?: return null
    val owner = method.substringBeforeLast('.').replace(LAMBDA_ADDRESS, "")
    return NativeCrash.Frame(owner, method.substringAfterLast('.'), native = false)
}

private const val QUAY = "java_command: quay.desktop.MainKt"
private const val BUNDLE = "io.github.bierdav.quay"
private const val MAX_FRAMES = 100
private val SIGNAL = Regex("""^#\s+(SIG[A-Z]+) \(""", RegexOption.MULTILINE)
private val VERSION = Regex("""-Dquay\.version=(\S+)""")

/** `C  [libskiko-macos-arm64.dylib+0x12eaf4]  SkCanvas::restore()+0x60` */
private val NATIVE_FRAME = Regex("""^[CV]\s+\[(.+?)\+0x[0-9a-f]+]\s*(.*?)(?:\+0x[0-9a-f]+)?$""")

/** `j  quay.Example.run(J)V+8` interpreted, `J 8186 c2 quay.Example.run(J)V (124 bytes) @ …` compiled. */
private val JAVA_FRAME = Regex("""^[jJ]\s+(?:\d+\s+)?(?:%\s+)?(?:c[12]\s+)?([^\s(]+)\(""")
private val LAMBDA_ADDRESS = Regex("""\+0x[0-9a-f]+""")
private val UNPACKED = Regex("""^(quay-native)-\d+""")
