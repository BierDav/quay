plugins {
    alias(libs.plugins.quay.android.library)
}

android {
    namespace = "io.github.bierdav.quay.ui.tv"
}

dependencies {
    implementation(project(":ui:shared"))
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
}
