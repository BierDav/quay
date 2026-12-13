plugins {
    alias(libs.plugins.quay.android.library)
}

android {
    namespace = "io.github.bierdav.quay.ui.tv"
}

dependencies {
    implementation(project(":ui:shared"))
    implementation(libs.compose.runtime)
    implementation(libs.compose.foundation)
    implementation(libs.compose.ui)
    implementation(libs.androidx.tv.material)
    implementation(libs.lifecycle.runtime.compose)
}
