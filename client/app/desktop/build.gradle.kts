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
    implementation(project(":core:api"))
    implementation(project(":ui:shared"))
    implementation(project(":core:ui"))
    implementation(project(":core:data"))
    implementation(libs.compose.runtime)
    implementation(libs.compose.foundation)
    implementation(libs.compose.ui)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.material3)
    implementation(libs.compose.desktop.jvm)
    implementation(libs.coil.compose)
    implementation(libs.koin.core)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.powersync.core)
    implementation(libs.powersync.sqldelight)
    implementation(libs.sqldelight.coroutines)
    implementation(libs.nucleus.application)
    implementation(libs.nucleus.window.runtime)
    implementation(libs.nucleus.window.material3)
}

nucleus.application {
    mainClass = "quay.desktop.MainKt"
    nucleusOptimization = true
    jvmArgs += listOf("-Dapple.awt.application.name=Quay", "-Xdock:name=Quay")

    nativeDistributions {
        targetFormats(TargetFormat.Dmg)
        modules("jdk.httpserver", "java.prefs")
        packageName = "Quay"
        // Release builds pass the tag's version (-Pquay.version=1.2.3).
        packageVersion = providers.gradleProperty("quay.version").getOrElse("0.1.0")
        macOS {
            bundleID = "io.github.bierdav.quay"
            iconFile.set(project.file("src/main/resources/icon.icns"))
        }
    }
}
