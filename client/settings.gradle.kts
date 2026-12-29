pluginManagement {
    includeBuild("build-logic")

    // Schmäh (https://github.com/BierDav/schmaeh) translates Quay's UI strings. Its Kotlin SDK and Gradle plugin are
    // released as a static Maven repository tarball on GitHub, not on Maven Central, so the build fetches the
    // release that libs.versions.toml pins into .gradle/schmaeh-maven and checks it against the SHA-256 below.
    // pluginManagement runs before everything else in this file and cannot share its values, so
    // dependencyResolutionManagement repeats the directory.
    val schmaehChecksums = mapOf(
        "0.1.1-nightly.20261213" to "93791219e49248f11f2db069623ad7caf112b1c24dad1a983e9f744a90ad5f31",
    )
    val schmaehVersion = Regex("""(?m)^schmaeh\s*=\s*"([^"]+)"""")
        .find(file("gradle/libs.versions.toml").readText())
        ?.groupValues?.get(1)
        ?: error("gradle/libs.versions.toml has no schmaeh version")
    val schmaehChecksum = schmaehChecksums[schmaehVersion]
        ?: error("Add the SHA-256 of schmaeh-kotlin-maven.tgz $schmaehVersion to settings.gradle.kts")
    val schmaehMaven = file(".gradle/schmaeh-maven")
    val schmaehMarker = schmaehMaven.resolve(".$schmaehChecksum")
    if (!schmaehMarker.isFile) {
        val url = "https://github.com/BierDav/schmaeh/releases/download/v$schmaehVersion/schmaeh-kotlin-maven.tgz"
        val archive = File.createTempFile("schmaeh-kotlin-maven", ".tgz")
        try {
            val client = java.net.http.HttpClient.newBuilder()
                .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
                .build()
            val response = client.send(
                java.net.http.HttpRequest.newBuilder(java.net.URI(url)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofFile(archive.toPath()),
            )
            check(response.statusCode() == 200) { "Downloading $url failed: HTTP ${response.statusCode()}" }
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
                .joinToString("") { "%02x".format(it) }
            check(digest == schmaehChecksum) { "$url has SHA-256 $digest, expected $schmaehChecksum" }
            schmaehMaven.mkdirs()
            val tar = ProcessBuilder("tar", "-xzf", archive.absolutePath, "-C", schmaehMaven.absolutePath)
                .inheritIO()
                .start()
            check(tar.waitFor() == 0) { "Extracting $url failed" }
            schmaehMarker.writeText(schmaehVersion)
        } finally {
            archive.delete()
        }
    }

    repositories {
        maven(schmaehMaven) {
            name = "Schmäh SDK"
            content { includeGroup("io.github.bierdav.schmaeh") }
        }
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // Node.js, Yarn and Binaryen for the browser app (:app:web). Kotlin would add these as project
        // repositories, which this build forbids, so they live here (see the root build script).
        ivy("https://nodejs.org/dist") {
            name = "Node.js distributions"
            patternLayout { artifact("v[revision]/[artifact](-v[revision]-[classifier]).[ext]") }
            metadataSources { artifact() }
            content { includeModule("org.nodejs", "node") }
        }
        ivy("https://github.com/yarnpkg/yarn/releases/download") {
            name = "Yarn distributions"
            patternLayout { artifact("v[revision]/[artifact](-v[revision]).[ext]") }
            metadataSources { artifact() }
            content { includeModule("com.yarnpkg", "yarn") }
        }
        ivy("https://github.com/WebAssembly/binaryen/releases/download") {
            name = "Binaryen distributions"
            patternLayout { artifact("version_[revision]/[module]-version_[revision]-[classifier].[ext]") }
            metadataSources { artifact() }
            content { includeModule("com.github.webassembly", "binaryen") }
        }
        // Fetched and verified by pluginManagement above.
        maven(file(".gradle/schmaeh-maven")) {
            name = "Schmäh SDK"
            content { includeGroup("io.github.bierdav.schmaeh") }
        }
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "quay"

include(
    ":lint",
    ":core:api",
    ":core:data",
    ":core:player",
    ":core:telemetry",
    ":core:ui",
    ":core:youtube",
    ":ui:shared",
    ":ui:player",
    ":ui:tv",
    ":app:android",
    ":app:desktop",
    ":app:web",
)
