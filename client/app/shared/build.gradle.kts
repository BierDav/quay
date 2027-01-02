// The apps' own code, over the shared screens and the player: all of Android's, and what starts the updates. It is a
// multiplatform library and no app, because Overdub can only change those (docs/design.md, "Updates").
plugins {
    alias(libs.plugins.quay.cmp.library)
    alias(libs.plugins.ksp)
}

if (overdubbed) {
    configure<at.quickme.overdub.gradle.OverdubExtension> {
        // CI passes the version it builds with -Poverdub.release.
        release.set("local")
        publicKeys.set(listOf(overdubPublicKey))
        server.set("https://overdub.quickme.at/quay")
        keep.set("""QuayUpdates\.kt""")
        // Live previews reach the installed release too.
        embedInventory.set(true)
    }
    // Installed apps trust no computer that builds them.
    tasks.withType<at.quickme.overdub.gradle.GenerateOverdubSources>().configureEach { devServer.unset() }
}

kotlin {
    android {
        namespace = "io.github.bierdav.quay.shared"
    }

    sourceSets {
        val updates = if (overdubbed) "overdub" else "plain"
        androidMain { kotlin.srcDirs("src/$updates/kotlin", "src/${updates}Android/kotlin") }
        jvmMain { kotlin.srcDir("src/$updates/kotlin") }
        commonMain.dependencies {
            implementation(project(":core:api"))
            implementation(project(":core:data"))
            implementation(project(":core:telemetry"))
            implementation(project(":core:youtube"))
            api(project(":ui:shared"))
            implementation(project(":ui:player"))
            implementation(libs.compose.animation)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material.icons.extended)
            implementation(libs.compose.material3)
            implementation(libs.compose.runtime)
            implementation(libs.compose.ui)
            implementation(libs.kotlinx.coroutines.core)
        }
        androidMain {
            if (overdubbed) {
                // An Android library, which Samsung TVs build from its sources. Overdub needs them in a module of its own.
                kotlin.srcDir("../../ui/tv/src/main/kotlin")
            }
            dependencies {
                if (overdubbed) {
                    implementation(libs.androidx.tv.material)
                    implementation(libs.overdub.dev.android)
                    implementation(libs.overdub.dev.ui)
                } else {
                    implementation(project(":ui:tv"))
                }
                implementation(libs.androidx.activity.compose)
                // The Cast device picker and controller dialogs (androidx.mediarouter) are AppCompat dialogs.
                implementation(libs.androidx.appcompat)
                implementation(libs.androidx.appfunctions)
                implementation(libs.androidx.media3.cast)
                implementation(libs.androidx.media3.exoplayer)
                implementation(libs.androidx.media3.exoplayer.hls)
                implementation(libs.androidx.media3.session)
                implementation(libs.androidx.media3.ui)
                implementation(libs.androidx.mediarouter)
                implementation(libs.coil.compose)
                implementation(libs.haze.core)
                implementation(libs.haze.blur)
                implementation(libs.koin.core)
                implementation(libs.lifecycle.runtime.compose)
                implementation(libs.lifecycle.viewmodel.compose)
                implementation(libs.powersync.core)
            }
        }
        // ExoPlayer on the JVM under Robolectric, with Media3's fake clock and renderers: no emulator or device.
        getByName("androidHostTest").dependencies {
            implementation(kotlin("test"))
            implementation(libs.robolectric)
            implementation(libs.androidx.media3.test.utils)
            implementation(libs.androidx.media3.test.utils.robolectric)
        }
    }
}

dependencies { add("kspAndroid", libs.androidx.appfunctions.compiler) }

// What the compiler writes of the assistants' functions, which Android reads from the app's assets. KSP leaves it out of
// a multiplatform library.
kotlin.sourceSets.androidMain {
    resources.srcDir(
        files(layout.buildDirectory.dir("generated/ksp/android/androidMain/resources")).builtBy("kspAndroidMain"),
    )
}
