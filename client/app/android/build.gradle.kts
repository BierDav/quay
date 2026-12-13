plugins {
    alias(libs.plugins.quay.android.application)
}

android {
    namespace = "io.github.bierdav.quay"

    defaultConfig {
        applicationId = "io.github.bierdav.quay"
        versionCode = 1
        versionName = "0.1.0-dev"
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
    implementation(project(":core:data"))
    implementation(project(":ui:shared"))
    implementation(project(":ui:tv"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.runtime)
    implementation(libs.compose.ui)
    implementation(libs.koin.core)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.powersync.core)
    implementation(libs.powersync.sqldelight)
}
