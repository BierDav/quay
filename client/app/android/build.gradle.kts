plugins {
    alias(libs.plugins.quay.android.application)
}

val quayServerUrl = providers.gradleProperty("quayServerUrl").orElse("")

android {
    namespace = "io.github.bierdav.quay"

    buildFeatures.buildConfig = true

    defaultConfig {
        applicationId = "io.github.bierdav.quay"
        versionCode = 2
        versionName = "0.1.0-dev"
        val escapedServerUrl = quayServerUrl.get().replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "QUAY_SERVER_URL", "\"$escapedServerUrl\"")
    }

    buildTypes {
        release {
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
    implementation(project(":core:youtube"))
    implementation(project(":ui:shared"))
    implementation(project(":ui:tv"))
    implementation(libs.androidx.activity.compose)
    // The Cast device picker and controller dialogs (androidx.mediarouter) are AppCompat dialogs.
    implementation(libs.androidx.appcompat)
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
    implementation(libs.powersync.sqldelight)
    implementation(libs.sqldelight.coroutines)
}
