pluginManagement {
    includeBuild("build-logic")

    // Schmäh (https://github.com/BierDav/schmaeh) translates Quay's UI strings. Its Kotlin SDK and Gradle plugin, and
    // those of Overdub, are released as a static Maven repository on GitHub, not on Maven Central, so the build fetches
    // the releases that libs.versions.toml pins into .gradle/<name>-maven and checks them against the SHA-256 below.
    // pluginManagement runs before everything else in this file and cannot share its values, so
    // dependencyResolutionManagement repeats the directory.
    fun release(key: String, checksums: Map<String, String>, url: (String) -> String): File {
        val version = Regex("""(?m)^$key\s*=\s*"([^"]+)"""")
            .find(file("gradle/libs.versions.toml").readText())
            ?.groupValues?.get(1)
            ?: error("gradle/libs.versions.toml has no $key version")
        val checksum = checksums[version] ?: error("Add the SHA-256 of ${url(version)} to settings.gradle.kts")
        val maven = file(".gradle/$key-maven")
        val marker = maven.resolve(".$checksum")
        if (marker.isFile) return maven
        val archive = File.createTempFile("$key-maven", null)
        try {
            val client = java.net.http.HttpClient.newBuilder()
                .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
                .build()
            val response = client.send(
                java.net.http.HttpRequest.newBuilder(java.net.URI(url(version))).build(),
                java.net.http.HttpResponse.BodyHandlers.ofFile(archive.toPath()),
            )
            check(response.statusCode() == 200) { "Downloading ${url(version)} failed: HTTP ${response.statusCode()}" }
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
                .joinToString("") { "%02x".format(it) }
            check(digest == checksum) { "${url(version)} has SHA-256 $digest, expected $checksum" }
            maven.mkdirs()
            if (url(version).endsWith(".zip")) {
                java.util.zip.ZipInputStream(archive.inputStream().buffered()).use { zip ->
                    generateSequence { zip.nextEntry }.filterNot { it.isDirectory }.forEach { entry ->
                        val output = maven.resolve(entry.name).normalize()
                        check(output.startsWith(maven)) { "${entry.name} is outside of the archive" }
                        output.parentFile.mkdirs()
                        output.outputStream().use { zip.copyTo(it) }
                    }
                }
            } else {
                val tar = ProcessBuilder("tar", "-xzf", archive.absolutePath, "-C", maven.absolutePath)
                    .inheritIO()
                    .start()
                check(tar.waitFor() == 0) { "Extracting ${url(version)} failed" }
            }
            marker.writeText(version)
        } finally {
            archive.delete()
        }
        return maven
    }
    val schmaehMaven = release(
        "schmaeh",
        mapOf("0.1.1-nightly.20261213" to "93791219e49248f11f2db069623ad7caf112b1c24dad1a983e9f744a90ad5f31"),
    ) { "https://github.com/BierDav/schmaeh/releases/download/v$it/schmaeh-kotlin-maven.tgz" }
    // Overdub updates the installed apps and shows previews in them.
    val overdubMaven = release(
        "overdub",
        mapOf("0.1.0-beta.11" to "8ce7b53fe05823af4088df4635fb3acf608476024a2a654f2456479145e509ca"),
    ) { "https://github.com/BierDav/overdub/releases/download/v$it/overdub-maven-$it.zip" }

    repositories {
        maven(schmaehMaven) {
            name = "Schmäh SDK"
            content { includeGroup("io.github.bierdav.schmaeh") }
        }
        maven(overdubMaven) {
            name = "Overdub"
            content { includeGroupAndSubgroups("at.quickme.overdub") }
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
        maven(file(".gradle/overdub-maven")) {
            name = "Overdub"
            content { includeGroupAndSubgroups("at.quickme.overdub") }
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
    ":app:shared",
    ":app:android",
    ":app:desktop",
    ":app:web",
)
