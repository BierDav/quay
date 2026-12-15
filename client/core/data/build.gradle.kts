plugins {
    alias(libs.plugins.quay.kmp.library)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.sqldelight)
}

kotlin {
    android {
        namespace = "io.github.bierdav.quay.core.data"
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":core:api"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.koin.core)
            implementation(libs.powersync.core)
            implementation(libs.sqldelight.runtime)
            implementation(libs.sqldelight.coroutines)
        }
        jvmMain.dependencies {
            implementation(libs.powersync.sqldelight)
        }
        androidMain.dependencies {
            implementation(libs.powersync.sqldelight)
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
            implementation(libs.sqldelight.sqlite.driver)
            implementation(libs.turbine)
        }
    }
}

sqldelight {
    databases {
        create("QuayDatabase") {
            packageName.set("quay.data.db")
            generateAsync.set(true)
        }
    }
}
