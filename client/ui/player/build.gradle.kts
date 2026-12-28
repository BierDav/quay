plugins {
    alias(libs.plugins.quay.cmp.library)
}

kotlin {
    android {
        namespace = "io.github.bierdav.quay.ui.player"
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":ui:shared"))
            implementation(project(":core:telemetry"))
            api(libs.nucleus.media.player)
            implementation(libs.compose.runtime)
            implementation(libs.compose.animation)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.material3)
            implementation(libs.compose.material.icons.extended)
            implementation(libs.coil.compose)
            implementation(libs.haze.core)
            implementation(libs.haze.blur)
            implementation(libs.navigationevent.compose)
            implementation(libs.lifecycle.runtime.compose)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmMain.dependencies {
            implementation(libs.nucleus.window.runtime)
        }
        // Headless player tests: a fake Nucleus engine drives the real player screen without video or a device.
        jvmTest.dependencies {
            implementation(project(":core:telemetry"))
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.compose.ui.test)
            implementation(libs.compose.desktop.jvm)
            implementation(libs.powersync.core)
            implementation(libs.ktor.client.mock)
        }
        findByName("wasmJsMain")?.dependencies {
            // Registers hls.js with the browser engine; Quay's streams are HLS.
            implementation(libs.nucleus.media.hls)
        }
    }
}

// Compose's runDesktopComposeUiTest keeps kotlinx's default one-minute runTest timeout; CPU rendering on CI is slow.
tasks.withType<Test>().configureEach {
    systemProperty("kotlinx.coroutines.test.default_timeout", "6m")
    // `./gradlew … -Dquay.screenshotDir=<dir>` reaches Gradle, not the forked test JVMs; pass it on to them.
    providers.systemProperty("quay.screenshotDir").orNull?.let { systemProperty("quay.screenshotDir", it) }
}
