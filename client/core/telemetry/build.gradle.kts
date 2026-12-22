plugins {
    alias(libs.plugins.quay.cmp.library)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    android {
        namespace = "io.github.bierdav.quay.core.telemetry"
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":core:api"))
            implementation(libs.compose.runtime)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        // Sentry's Java SDK, which Android and the Mac app share; the browser app has its own (:app:web).
        val sentryJavaMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                implementation(libs.sentry)
            }
        }
        androidMain {
            dependsOn(sentryJavaMain)
            dependencies {
                implementation(libs.sentry.android)
                implementation(libs.curtains)
            }
        }
        jvmMain {
            dependsOn(sentryJavaMain)
            dependencies {
                implementation(libs.compose.foundation)
                implementation(libs.compose.ui)
            }
        }
        jvmTest.dependencies {
            implementation(libs.compose.ui.test)
            implementation(libs.compose.desktop.jvm)
        }
    }
}
