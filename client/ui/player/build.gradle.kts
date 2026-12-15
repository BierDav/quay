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
            implementation(libs.sqldelight.coroutines)
            implementation(libs.kotlinx.coroutines.core)
        }
        jvmMain.dependencies {
            implementation(libs.nucleus.window.runtime)
        }
        wasmJsMain.dependencies {
            // Registers hls.js with the browser engine; Quay's streams are HLS.
            implementation(libs.nucleus.media.hls)
        }
    }
}
