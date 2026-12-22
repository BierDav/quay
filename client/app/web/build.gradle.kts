import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.quay.lint)
}

kotlin {
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        outputModuleName.set("quay")
        browser {
            commonWebpackConfig {
                outputFileName = "quay.js"
            }
        }
        binaries.executable()
    }

    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=kotlin.time.ExperimentalTime",
            "-opt-in=kotlin.uuid.ExperimentalUuidApi",
        )
    }

    sourceSets {
        wasmJsMain.dependencies {
            implementation(project(":core:api"))
            implementation(project(":core:data"))
            implementation(project(":core:telemetry"))
            implementation(project(":core:ui"))
            implementation(project(":ui:shared"))
            implementation(project(":ui:player"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.material3)
            // Picture in picture and Cast icons (quay.web.cast).
            implementation(libs.compose.material.icons.extended)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.lifecycle.runtime.compose)
            implementation(libs.nucleus.media.player)
            implementation(libs.powersync.core)
            // nucleus media-hls imports hls.js on the first HLS stream.
            implementation(npm("hls.js", libs.versions.hlsjs.get()))
            // telemetry.mjs imports it once the server names a Sentry project.
            implementation(npm("@sentry/browser", libs.versions.sentryBrowser.get()))
        }
    }
}
