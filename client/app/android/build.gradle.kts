plugins {
    alias(libs.plugins.quay.android.application)
    alias(libs.plugins.ksp)
}

val quayServerUrl = providers.gradleProperty("quayServerUrl").orElse("")

// CI release builds pass -Pquay.version=0.1.<run number>; its last part is the version code, so every release
// updates the one before it.
val quayVersion = providers.gradleProperty("quay.version")

// The release key lives in CI secrets (and the owner's keychain). Without it a release build stays unsigned.
val releaseKeystore = providers.environmentVariable("QUAY_ANDROID_KEYSTORE")
val releaseKeystorePassword = providers.environmentVariable("QUAY_ANDROID_KEYSTORE_PASSWORD")

android {
    namespace = "io.github.bierdav.quay"

    buildFeatures.buildConfig = true

    defaultConfig {
        applicationId = "io.github.bierdav.quay"
        versionCode = quayVersion.map { it.substringAfterLast('.').toInt() }.getOrElse(2)
        versionName = quayVersion.getOrElse("0.1.0-dev")
        val escapedServerUrl = quayServerUrl.get().replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "QUAY_SERVER_URL", "\"$escapedServerUrl\"")
    }

    signingConfigs {
        if (releaseKeystore.isPresent) {
            create("release") {
                storeFile = file(releaseKeystore.get())
                storePassword = releaseKeystorePassword.get()
                keyAlias = "quay"
                keyPassword = releaseKeystorePassword.get()
            }
        }
    }

    // Robolectric unit tests (src/test) read the merged manifest and resources.
    testOptions.unitTests.isIncludeAndroidResources = true

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":core:data"))
    implementation(project(":core:telemetry"))
    implementation(project(":core:youtube"))
    implementation(project(":ui:shared"))
    implementation(project(":ui:player"))
    if (!providers.gradleProperty("overdub.release").isPresent) implementation(project(":ui:tv"))
    implementation(libs.androidx.activity.compose)
    // The Cast device picker and controller dialogs (androidx.mediarouter) are AppCompat dialogs.
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.appfunctions)
    ksp(libs.androidx.appfunctions.compiler)
    implementation(libs.androidx.media3.cast)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.mediarouter)
    implementation(libs.compose.animation)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.material3)
    implementation(libs.compose.runtime)
    implementation(libs.compose.ui)
    implementation(libs.coil.compose)
    implementation(libs.haze.core)
    implementation(libs.haze.blur)
    implementation(libs.koin.core)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.powersync.core)
    // ExoPlayer on the JVM under Robolectric, with Media3's fake clock and renderers: no emulator or device.
    testImplementation(kotlin("test"))
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.media3.test.utils)
    testImplementation(libs.androidx.media3.test.utils.robolectric)
}
