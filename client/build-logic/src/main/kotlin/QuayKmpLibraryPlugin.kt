import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

/** What installed apps check updates and releases with. The private key is the secret QUAY_OVERDUB_KEY. */
val overdubPublicKey = "BKc5++ThCUnTE22FDBmpt/YWrkUXk6J7+tlltYnSvMjMDD7F2Q9aANP6xbJXxuaGBQokpQpgFkA2gu83uT39Bn4="

/**
 * Whether this build is for Overdub: a native release, an update of one, or a live preview. Each of them sets a
 * property of Overdub's. Everyday builds leave the plugin out, and with it what it adds to every function.
 */
val Project.overdubbed: Boolean
    get() = providers.gradlePropertiesPrefixedBy("overdub.").get().isNotEmpty()

/** The generated API client and the database, whose changes come with a native release. */
private val NATIVE_ONLY = setOf(":core:api", ":core:data")

class QuayKmpLibraryPlugin : Plugin<Project> {
    @OptIn(ExperimentalWasmDsl::class)
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("org.jetbrains.kotlin.multiplatform")
        pluginManager.apply("com.android.kotlin.multiplatform.library")
        pluginManager.apply("quay.lint")
        val updatable = overdubbed && path !in NATIVE_ONLY
        if (updatable) pluginManager.apply("at.quickme.overdub")

        extensions.configure<KotlinMultiplatformExtension> {
            jvm()
            // Overdub's runtime has no Wasm variant. The web app always builds separately from native releases.
            // The browser's app is :app:web.
            if (!updatable && path != ":app:shared") wasmJs { browser() }
            extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
                compileSdk {
                    version = release(37) {
                        minorApiLevel = 1
                    }
                }
                minSdk = 26
                // Robolectric tests of :app:shared read the merged manifest and resources.
                withHostTest { isIncludeAndroidResources = path == ":app:shared" }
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
