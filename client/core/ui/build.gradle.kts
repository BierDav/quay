import groovy.json.JsonOutput
import groovy.json.JsonSlurper

plugins {
    alias(libs.plugins.quay.cmp.library)
    alias(libs.plugins.schmaeh)
}

kotlin {
    android {
        namespace = "io.github.bierdav.quay.core.ui"
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.material3)
            api(libs.compose.components.resources)
            implementation(libs.kotlinx.coroutines.core)
        }
        // Schmäh's Kotlin SDK has no wasmJs target yet, so the browser renders the bundled English strings
        // (see QuayStrings.wasmJs.kt).
        androidMain.dependencies {
            implementation(libs.schmaeh.compose)
            implementation(libs.ktor.client.okhttp)
        }
        jvmMain.dependencies {
            implementation(libs.schmaeh.compose)
            implementation(libs.ktor.client.cio)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

compose.resources {
    publicResClass = true
    packageOfResClass = "quay.ui.resources"
}

// The app and Schmäh's Git importer must see the same catalog, including argument types and names.
schmaeh {
    baseUrl.set(providers.gradleProperty("schmaehUrl"))
    project = "quay"
    channel = "stable"
    packageName = "quay.ui.i18n.generated"
}

val gitCatalog = rootProject.file("../catalog.json")
val generatedCatalog =
    layout.buildDirectory.file("schmaeh/catalog.json").map { file ->
        val json = file.asFile.readText()
        val entries = (JsonSlurper().parseText(json) as Map<*, *>)["entries"]
        check(entries is Map<*, *> && entries.isNotEmpty()) { "Schmäh generated an empty catalog" }
        JsonOutput.prettyPrint(json, true) + "\n"
    }

tasks.register("updateSchmaehCatalog") {
    group = "schmaeh"
    dependsOn("generateSchmaehCatalog")
    doLast { gitCatalog.writeText(generatedCatalog.get()) }
}

val checkSchmaehCatalog =
    tasks.register("checkSchmaehCatalog") {
        group = "verification"
        dependsOn("generateSchmaehCatalog")
        doLast {
            check(gitCatalog.isFile && gitCatalog.readText() == generatedCatalog.get()) {
                "Run ./gradlew :core:ui:updateSchmaehCatalog from client and commit catalog.json"
            }
        }
    }

tasks.named("check") { dependsOn(checkSchmaehCatalog) }
