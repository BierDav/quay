plugins {
    alias(libs.plugins.quay.cmp.library)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.overdub) apply false
}

val nativeRelease = providers.gradleProperty("overdub.release")
if (nativeRelease.isPresent) {
    apply(plugin = "at.quickme.overdub")
    configure<at.quickme.overdub.gradle.OverdubExtension> {
        release.set(nativeRelease)
        keep.set("""(QuayUpdates|UpdateVersions)\.kt""")
        releases.set(layout.buildDirectory.dir("overdub/releases"))
    }
}

kotlin {
    android {
        namespace = "io.github.bierdav.quay.ui.shared"
    }

    sourceSets {
        val updates = if (nativeRelease.isPresent) "src/overdub/kotlin" else "src/plain/kotlin"
        androidMain { kotlin.srcDir(updates) }
        jvmMain { kotlin.srcDir(updates) }
        if (nativeRelease.isPresent) {
            // Overdub instruments KMP modules. Include the Android-only TV screens in this host.
            androidMain {
                kotlin.srcDir("../tv/src/main/kotlin")
                dependencies {
                    implementation(libs.androidx.activity.compose)
                    implementation(libs.androidx.tv.material)
                }
            }
        }
        commonMain.dependencies {
            api(project(":core:api"))
            api(project(":core:data"))
            api(project(":core:player"))
            api(project(":core:ui"))
            // api: the TV build shows the same paged lists.
            api(libs.paging.compose)
            implementation(libs.powersync.core)
            implementation(libs.compose.runtime)
            implementation(libs.compose.animation)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.material3)
            implementation(libs.compose.material3.adaptive)
            implementation(libs.compose.material3.adaptive.layout)
            implementation(libs.compose.material3.adaptive.navigation)
            implementation(libs.compose.material3.navigation.suite)
            implementation(libs.compose.material.icons.extended)
            implementation(libs.compose.components.resources)
            // api: QuayRoute, which apps and the TV build and keep, is a NavKey.
            api(libs.navigation3.ui)
            api(libs.lifecycle.viewmodel)
            implementation(libs.lifecycle.viewmodel.compose)
            implementation(libs.lifecycle.viewmodel.navigation3)
            implementation(libs.lifecycle.runtime.compose)
            implementation(libs.koin.core)
            implementation(libs.koin.compose)
            implementation(libs.koin.compose.viewmodel)
            implementation(libs.coil.compose)
            implementation(libs.haze.core)
            implementation(libs.haze.blur)
            implementation(libs.materialkolor.utilities)
            implementation(libs.coil.network.ktor3)
            // The logos TMDB has as SVGs, which it serves as SVG at every size: without it they fall back to the name.
            implementation(libs.coil.svg)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.turbine)
            implementation(libs.paging.testing)
        }
        // Exercise the real version picker and signature checks without instrumenting the test app.
        if (!nativeRelease.isPresent) {
            jvmTest {
                kotlin.srcDir("src/overdub/kotlin")
                kotlin.exclude("**/QuayUpdates.kt")
                dependencies { implementation(libs.overdub.runtime) }
            }
        }
        jvmTest.dependencies {
            implementation(libs.compose.ui.test)
            implementation(libs.compose.desktop.jvm)
            implementation(libs.ktor.client.mock)
        }
    }
}

// Compose's runDesktopComposeUiTest wraps each test in a kotlinx runTest that ignores testTimeout and keeps the
// default minute. Linux CI renders on the CPU, where one tall Home frame with blur can take most of that minute.
tasks.withType<Test>().configureEach {
    systemProperty("kotlinx.coroutines.test.default_timeout", "6m")
    // The render tests dominate and each mostly keeps one core busy, so spread the classes over separate test
    // JVMs. CI runs this task in a job of its own on a 4-core runner.
    maxParallelForks = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    // `./gradlew … -Dquay.screenshotDir=<dir>` reaches Gradle, not the forked test JVMs; pass it on to them.
    providers.systemProperty("quay.screenshotDir").orNull?.let { systemProperty("quay.screenshotDir", it) }
}
