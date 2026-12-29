plugins {
    alias(libs.plugins.quay.android.library)
}

android {
    namespace = "io.github.bierdav.quay.ui.tv"

    // Robolectric unit tests (src/test) read the merged manifest and resources.
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    implementation(project(":ui:shared"))
    implementation(project(":core:telemetry"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.coil.compose)
    implementation(libs.compose.runtime)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.ui)
    implementation(libs.androidx.tv.material)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.lifecycle.runtime.compose)
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.robolectric)
}
