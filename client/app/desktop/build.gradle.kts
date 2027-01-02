import dev.nucleusframework.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.nucleus)
    alias(libs.plugins.quay.lint)
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(project(":app:shared"))
    implementation(project(":core:api"))
    implementation(project(":ui:shared"))
    implementation(project(":ui:player"))
    implementation(project(":core:ui"))
    implementation(project(":core:data"))
    implementation(project(":core:telemetry"))
    implementation(project(":core:youtube"))
    implementation(libs.compose.runtime)
    implementation(libs.compose.animation)
    implementation(libs.compose.foundation)
    implementation(libs.compose.ui)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.material3)
    implementation(libs.compose.desktop.jvm)
    implementation(libs.coil.compose)
    implementation(libs.haze.core)
    implementation(libs.haze.blur)
    implementation(libs.koin.core)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.navigationevent.compose)
    implementation(libs.powersync.core)
    implementation(libs.nucleus.application)
    implementation(libs.nucleus.window.runtime)
    implementation(libs.nucleus.window.material3)
    implementation(libs.nucleus.media.player)
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.compose.ui.test)
}

if (System.getProperty("os.name").startsWith("Mac")) {
    val sources =
        layout.projectDirectory
            .dir("src/main/macos")
            .asFileTree
            .matching { include("*.m") }
    val nativeDir = layout.buildDirectory.dir("generated/trackpadBack")
    val javaIncludes = file(System.getProperty("java.home")).resolve("include")
    val compileTrackpadBack =
        tasks.register<Exec>("compileTrackpadBack") {
            val library = nativeDir.get().file("libquay-trackpad.dylib").asFile
            inputs.files(sources)
            inputs.files(
                layout.projectDirectory
                    .dir("src/main/macos")
                    .asFileTree
                    .matching { include("*.h") },
            )
            outputs.file(library)
            doFirst { library.parentFile.mkdirs() }
            commandLine(
                "xcrun",
                "clang",
                "-dynamiclib",
                "-fobjc-arc",
                "-framework",
                "AppKit",
                "-framework",
                "QuartzCore",
                "-framework",
                "MediaPlayer",
                "-framework",
                "AVFoundation",
                "-framework",
                "CoreMedia",
                "-framework",
                "AVKit",
                "-I$javaIncludes",
                "-I$javaIncludes/darwin",
                *sources.files.sorted().toTypedArray(),
                "-o",
                library,
            )
        }
    tasks.processResources {
        dependsOn(compileTrackpadBack)
        from(nativeDir)
    }
}

nucleus.application {
    mainClass = "quay.desktop.MainKt"
    nucleusOptimization = true
    jvmArgs += listOf("-Dapple.awt.application.name=Quay", "-Xdock:name=Quay")
    // What telemetry reports as; a build without one is a developer's.
    providers.gradleProperty("quay.version").orNull?.let { jvmArgs += "-Dquay.version=$it" }

    nativeDistributions {
        targetFormats(TargetFormat.Dmg)
        // Overdub verifies the signature of each update with the JDK's EC provider.
        modules("jdk.httpserver", "java.prefs", "jdk.crypto.ec")
        packageName = "Quay"
        // Release builds pass the CI-assigned version (-Pquay.version=0.1.23).
        packageVersion = providers.gradleProperty("quay.version").getOrElse("0.1.0")
        macOS {
            bundleID = "io.github.bierdav.quay"
            iconFile.set(project.file("src/main/resources/icon.icns"))
            // Quay finds AirPlay TVs on the local network and plays on them for the profile's other devices.
            infoPlist {
                extraKeysRawXml =
                    """
                    <key>NSLocalNetworkUsageDescription</key>
                    <string>Quay finds the AirPlay TVs on your network so your other devices can play on them through this Mac.</string>
                    <key>NSBonjourServices</key>
                    <array>
                        <string>_airplay._tcp</string>
                    </array>
                    """.trimIndent()
            }
        }
    }
}
