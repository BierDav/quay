package quay.telemetry

import io.sentry.IScopes
import io.sentry.SentryEvent
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.protocol.SentryId
import java.io.File
import java.io.StringWriter
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrashLogsTest {
    private val directory = Files.createTempDirectory("quay-crashes").toFile()
    private val reports = Files.createTempDirectory("quay-reports").toFile()
    private val preferences = Preferences.userRoot().node("io/github/bierdav/quay/test-${UUID.randomUUID()}")
    private val sent = mutableListOf<SentryEvent>()
    private val scopes = Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(IScopes::class.java),
    ) { _, method, args ->
        check(method.name == "captureEvent") { "Unexpected ${method.name}" }
        sent += args.first() as SentryEvent
        SentryId.EMPTY_ID
    } as IScopes

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
        reports.deleteRecursively()
        preferences.removeNode()
    }

    @Test
    fun `a crash in native code is reported once, by the version that crashed`() {
        log(pid = 1, text = LOG)
        val logs = CrashLogs(preferences, directory, reports)
        logs.report(scopes)
        logs.report(scopes)

        val event = sent.single()
        assertEquals(SentryLevel.FATAL, event.level)
        assertEquals("quay@0.1.539", event.release)
        val exception = event.exceptions!!.single()
        assertEquals("SIGSEGV", exception.type)
        assertEquals("Crashed in objc_retainAutoreleaseReturnValue", exception.value)
        assertEquals(false, exception.mechanism?.isHandled)
        assertEquals(
            listOf(
                "kotlin.coroutines.jvm.internal.BaseContinuationImpl" to "resumeWith",
                "quay.desktop.player.TaoPlayerWindow${'$'}${'$'}Lambda" to "invoke",
                "quay.desktop.player.MacPlayerWindow" to "unwatchFullscreen",
                "quay-native.dylib" to "Java_quay_desktop_player_MacPlayerWindow_unwatchFullscreen",
                "libobjc.A.dylib" to "objc_retainAutoreleaseReturnValue",
            ),
            exception.stacktrace!!.frames!!.map { (it.module ?: it.`package`) to it.function },
        )
        // The log also quotes the environment.
        val report = StringWriter().also { SentryOptions().serializer.serialize(event, it) }.toString()
        assertTrue("unwatchFullscreen" in report)
        assertFalse("hunter2" in report)

        log(pid = 2, text = LOG, at = System.currentTimeMillis() + 5_000)
        logs.report(scopes)
        assertEquals(2, sent.size)
    }

    @Test
    fun `other programs' crashes and old ones are left alone`() {
        assertNull(parseCrashLog(LOG.replace("quay.desktop.MainKt", "org.gradle.launcher.GradleMain")))
        log(pid = 3, text = LOG, at = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1_000)
        CrashLogs(preferences, directory, reports).report(scopes)
        assertEquals(0, sent.size)
    }

    @Test
    fun `macOS's report counts where the JVM left no log`() {
        // The JVM logged the first of these itself, and the second is another app's.
        log(pid = 1, text = LOG)
        report("Quay-1.ips", REPORT.replace("61939", "1"))
        report("Quay-2.ips", REPORT.replace("io.github.bierdav.quay", "com.example.quay"))
        report("Quay-3.ips", "not JSON")
        report("Quay-4.ips", REPORT)
        CrashLogs(preferences, directory, reports).report(scopes)

        assertEquals(setOf("SIGSEGV", "Objective-C exception"), sent.map { it.exceptions!!.single().type }.toSet())
        assertEquals(2, sent.size)
        val event = sent.single { it.exceptions!!.single().type == "Objective-C exception" }
        assertEquals("quay@0.1.540", event.release)
        assertEquals(
            listOf("quay-native.dylib" to "-[QuayWindow show]", "CoreFoundation" to "__exceptionPreprocess"),
            event.exceptions!!.single().stacktrace!!.frames!!.map { it.`package` to it.function },
        )
        val report = StringWriter().also { SentryOptions().serializer.serialize(event, it) }.toString()
        assertFalse("hunter2" in report)

        // Any other crash has only the stack of the thread it happened on.
        val crash = parseCrashReport(REPORT.replace("lastExceptionBacktrace", "none"))!!
        assertEquals("SIGABRT", crash.signal)
        assertEquals(listOf("__pthread_kill"), crash.frames.map { it.function })
    }

    private fun report(name: String, text: String) = File(reports, name).writeText(text)

    private fun log(pid: Int, text: String, at: Long = System.currentTimeMillis()) =
        File(directory, "hs_err_pid$pid.log").apply {
            writeText(text)
            setLastModified(at)
        }

    private companion object {
        /** Cut down from one macOS 27 wrote for an uncaught Objective-C exception. */
        val REPORT = """
            |{"app_name":"Quay","app_version":"0.1.540","bundleID":"io.github.bierdav.quay","bug_type":"309"}
            |{
            |  "pid" : 61939,
            |  "exception" : {"codes":"0x0, 0x0","type":"EXC_CRASH","signal":"SIGABRT"},
            |  "asi" : {"libsystem_c.dylib":["abort() called"],"CoreFoundation":["reason: hunter2"]},
            |  "faultingThread" : 1,
            |  "threads" : [
            |    {"id":1,"frames":[{"imageOffset":1,"symbol":"idle","imageIndex":0}]},
            |    {"triggered":true,"id":2,"frames":[{"imageOffset":2,"symbol":"__pthread_kill","imageIndex":0}]}
            |  ],
            |  "lastExceptionBacktrace" : [
            |    {"imageOffset":989092,"symbol":"__exceptionPreprocess","symbolLocation":164,"imageIndex":1},
            |    {"imageOffset":1752,"symbol":"-[QuayWindow show]","symbolLocation":48,"imageIndex":2}
            |  ],
            |  "usedImages" : [
            |    {"name":"libsystem_kernel.dylib"},{"name":"CoreFoundation"},{"name":"quay-native-16198612977951354259.dylib"}
            |  ]
            |}
        """.trimMargin()
        val LOG = """
            |#
            |# A fatal error has been detected by the Java Runtime Environment:
            |#
            |#  SIGSEGV (0xb) at pc=0x000000018a0ccd64, pid=41203, tid=259
            |#
            |# Problematic frame:
            |# C  [libobjc.A.dylib+0xcd64]  objc_retainAutoreleaseReturnValue+0x4c
            |#
            |Command Line: -Dquay.version=0.1.539 -Xdock:name=Quay quay.desktop.MainKt
            |
            |Native frames: (J=compiled Java code, j=interpreted, Vv=VM code, C=native code)
            |C  [libobjc.A.dylib+0xcd64]  objc_retainAutoreleaseReturnValue+0x4c
            |C  [quay-native-16198612977951354259.dylib+0xcd14]  Java_quay_desktop_player_MacPlayerWindow_unwatchFullscreen+0x20
            |j  quay.desktop.player.MacPlayerWindow.unwatchFullscreen(J)V+0
            |j  quay.desktop.player.TaoPlayerWindow${'$'}${'$'}Lambda+0x00001fff0082f800.invoke()Ljava/lang/Object;+4
            |J 8186 c2 kotlin.coroutines.jvm.internal.BaseContinuationImpl.resumeWith(Ljava/lang/Object;)V (124 bytes) @ 0x1 [0x2+0x64]
            |v  ~StubRoutines::call_stub_stub (stub gen) 0x000000011b554314
            |Java frames: (J=compiled Java code, j=interpreted, Vv=VM code)
            |j  quay.desktop.player.MacPlayerWindow.unwatchFullscreen(J)V+0
            |
            |java_command: quay.desktop.MainKt
            |
            |Environment Variables:
            |SECRET=hunter2
            |
        """.trimMargin()
    }
}
