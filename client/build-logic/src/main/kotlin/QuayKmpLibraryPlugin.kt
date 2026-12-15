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
            // The browser app (:app:web) served from quay.quickme.at. Shared tests run on the JVM and
            // Android; running them again in a headless browser would only add a browser to CI.
            wasmJs {
                browser {
                    testTask { enabled = false }
                }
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

        // Compose's check that wasm UI tests are bundled; there are none, see the wasmJs target above.
        tasks.matching { it.name == "checkComposeUiTestConfigurationForWasmJs" }.configureEach {
            enabled = false
        }

        tasks.withType<KotlinCompile>().configureEach {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_21)
            }
        }
    }
}
