import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity

fun main() {
    // Else core/data's databases log every line of their syncs.
    Logger.setMinSeverity(Severity.Warn)
    powerSyncTests()
    syncTests()
    serializationTests()
    dateTimeTests()
    mapTests()
    quayTests()
    finish()
}
