import com.diffplug.gradle.spotless.SpotlessExtension
import dev.detekt.gradle.extensions.DetektExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.getByType

class QuayLintPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")
        val ktlintVersion = libs.findVersion("ktlint").get().requiredVersion

        pluginManager.apply("dev.detekt")
        pluginManager.apply("com.diffplug.spotless")

        extensions.configure<DetektExtension> {
            buildUponDefaultConfig.set(true)
            parallel.set(true)
            config.setFrom(rootProject.file("config/detekt/detekt.yml"))
            val sourceDirs = listOf(
                "src/commonMain/kotlin",
                "src/androidMain/kotlin",
                "src/jvmMain/kotlin",
                "src/wasmJsMain/kotlin",
                "src/main/kotlin",
                "src/commonTest/kotlin",
                "src/jvmTest/kotlin",
                "src/androidHostTest/kotlin",
                "src/test/kotlin",
            ).map(::file).filter { it.exists() }
            source.setFrom(
                sourceDirs.map { dir ->
                    fileTree(dir) {
                        exclude("**/Generated*.kt")
                    }
                },
            )
        }

        dependencies {
            add("detektPlugins", libs.findLibrary("compose-rules-detekt").get())
        }

        extensions.configure<SpotlessExtension> {
            kotlin {
                target("src/**/*.kt")
                targetExclude("**/build/**", "**/Generated*.kt")
                ktlint(ktlintVersion).editorConfigOverride(
                    mapOf(
                        "ktlint_function_naming_ignore_when_annotated_with" to "Composable",
                        "max_line_length" to "120",
                    ),
                )
            }
            kotlinGradle {
                target("*.gradle.kts")
                ktlint(ktlintVersion)
            }
        }
    }
}
