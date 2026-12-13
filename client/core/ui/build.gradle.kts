plugins {
    alias(libs.plugins.quay.cmp.library)
}

kotlin {
    android {
        namespace = "io.github.bierdav.quay.core.ui"
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.material3)
            implementation(libs.compose.components.resources)
        }
    }
}

compose.resources {
    publicResClass = true
    packageOfResClass = "quay.ui.resources"
}
