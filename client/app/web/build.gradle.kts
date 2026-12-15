import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.quay.lint)
}

kotlin {
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        outputModuleName.set("quay")
        browser {
            commonWebpackConfig {
                outputFileName = "quay.js"
            }
        }
        binaries.executable()
    }

    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=kotlin.time.ExperimentalTime",
            "-opt-in=kotlin.uuid.ExperimentalUuidApi",
        )
    }

    sourceSets {
        wasmJsMain.dependencies {
            implementation(project(":core:api"))
            implementation(project(":core:data"))
            implementation(project(":core:ui"))
            implementation(project(":ui:shared"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.material3)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.lifecycle.runtime.compose)
            implementation(libs.powersync.core)
            implementation(npm("hls.js", libs.versions.hlsjs.get()))
        }
    }
}
