@file:Suppress("MatchingDeclarationName")

package co.touchlab.kermit

internal actual var defaultTag: String = ""

actual fun mutableLoggerConfigInit(logWriters: List<LogWriter>): MutableLoggerConfig = AtomicMutableLoggerConfig(logWriters)

actual fun platformLogWriter(messageStringFormatter: MessageStringFormatter): LogWriter = CommonWriter(messageStringFormatter)
