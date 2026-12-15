package quay.desktop

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.logging.Logger

/** Loads Quay's AppKit helpers (the Objective-C sources in src/main/macos), bundled as one dylib. */
internal object MacNative {
    val loaded by lazy {
        runCatching {
            val path = Files.createTempFile("quay-native-", ".dylib")
            path.toFile().deleteOnExit()
            checkNotNull(javaClass.getResourceAsStream("/libquay-trackpad.dylib")).use {
                Files.copy(it, path, StandardCopyOption.REPLACE_EXISTING)
            }
            System.load(path.toString())
        }.onFailure { Logger.getLogger(javaClass.name).warning("macOS helpers unavailable: $it") }.isSuccess
    }
}
