plugins {
    `kotlin-dsl`
}

dependencies {
    compileOnly(libs.android.gradle.plugin)
    compileOnly(libs.kotlin.gradle.plugin)
    compileOnly(libs.compose.gradle.plugin)
    compileOnly(libs.compose.compiler.gradle.plugin)
    implementation(libs.detekt.gradle.plugin)
    implementation(libs.spotless.gradle.plugin)
}

gradlePlugin {
    plugins {
        register("quayLint") {
            id = "quay.lint"
            implementationClass = "QuayLintPlugin"
        }
        register("quayKmpLibrary") {
            id = "quay.kmp.library"
            implementationClass = "QuayKmpLibraryPlugin"
        }
        register("quayCmpLibrary") {
            id = "quay.cmp.library"
            implementationClass = "QuayCmpLibraryPlugin"
        }
        register("quayAndroidLibrary") {
            id = "quay.android.library"
            implementationClass = "QuayAndroidLibraryPlugin"
        }
        register("quayAndroidApplication") {
            id = "quay.android.application"
            implementationClass = "QuayAndroidApplicationPlugin"
        }
    }
}
