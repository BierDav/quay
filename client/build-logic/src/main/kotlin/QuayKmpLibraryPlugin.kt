import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

class QuayKmpLibraryPlugin : Plugin<Project> {
    @OptIn(ExperimentalWasmDsl::class)
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("org.jetbrains.kotlin.multiplatform")
        pluginManager.apply("com.android.kotlin.multiplatform.library")
        pluginManager.apply("quay.lint")

        extensions.configure<KotlinMultiplatformExtension> {
            jvm()
            // Overdub's runtime has no Wasm variant. The web app always builds separately from native releases.
            if (target.parent?.name != "ui" || !target.providers.gradleProperty("overdub.release").isPresent) {
                wasmJs { browser() }
            }
            extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
                compileSdk {
                    version = release(37) {
                        minorApiLevel = 1
                    }
                }
                minSdk = 26
                withHostTest {}
            }
            compilerOptions {
                freeCompilerArgs.addAll(
                    "-Xexpect-actual-classes",
                    "-opt-in=kotlin.time.ExperimentalTime",
                    "-opt-in=kotlin.uuid.ExperimentalUuidApi",
                )
            }
        }

        // Shared tests run on the JVM and Android. Compiling, linking and running them again for a headless
        // browser would only slow CI down, so the wasm target builds main code only.
        tasks.matching { it.name.contains("WasmJs", ignoreCase = true) && it.name.contains("Test") }.configureEach {
            enabled = false
        }

        tasks.withType<KotlinCompile>().configureEach {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_21)
            }
        }
    }
}
