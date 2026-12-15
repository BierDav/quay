plugins {
    alias(libs.plugins.quay.cmp.library)
    alias(libs.plugins.schmaeh)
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
            api(libs.compose.components.resources)
            implementation(libs.kotlinx.coroutines.core)
        }
        // Schmäh's Kotlin SDK has no wasmJs target yet, so the browser renders the bundled English strings
        // (see QuayStrings.wasmJs.kt).
        androidMain.dependencies {
            implementation(libs.schmaeh.compose)
            implementation(libs.ktor.client.okhttp)
        }
        jvmMain.dependencies {
            implementation(libs.schmaeh.compose)
            implementation(libs.ktor.client.cio)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

compose.resources {
    publicResClass = true
    packageOfResClass = "quay.ui.resources"
}

// Quay's UI strings live in src/commonMain/composeResources/values/strings.xml (English, the source locale).
// Schmäh turns them into a catalog, CI uploads it with `./gradlew :core:ui:uploadSchmaehCatalog` (needs
// SCHMAEH_ADMIN_TOKEN), and the apps fetch the translations published for that exact catalog at runtime.
schmaeh {
    baseUrl = "https://schmaeh.quickme.at"
    project = "quay"
    channel = "stable"
    packageName = "quay.ui.i18n.generated"
}
