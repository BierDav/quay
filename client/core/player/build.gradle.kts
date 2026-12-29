plugins {
    alias(libs.plugins.quay.cmp.library)
}

kotlin {
    android {
        namespace = "io.github.bierdav.quay.core.player"
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":core:data"))
            implementation(project(":core:telemetry"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(project(":core:api"))
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        androidMain.dependencies {
            implementation(libs.androidx.media3.exoplayer)
            implementation(libs.androidx.media3.exoplayer.hls)
            implementation(libs.androidx.media3.ui)
        }
        jvmMain.dependencies {
            implementation(libs.nucleus.media.player)
        }
    }
}
