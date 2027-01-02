plugins {
    alias(libs.plugins.quay.android.application)
    alias(libs.plugins.overdub.apk) apply false
}

val quayServerUrl = providers.gradleProperty("quayServerUrl").orElse("")

// CI release builds pass -Pquay.version=0.1.<run number>; its last part is the version code, so every release
// updates the one before it.
val quayVersion = providers.gradleProperty("quay.version")

// The server's key for builds of branches, which `overdub track setup` prints. With it, releases install newer ones and
// the builds of branches from the server. Android only lets them replace each other if all have one version code, and
// nobody can go back to a lower one.
val branchKey = providers.gradleProperty("quay.trackKey")
val updatesItself = overdubbed && branchKey.isPresent

// The release key lives in CI secrets (and the owner's keychain). Without it a release build stays unsigned.
val releaseKeystore = providers.environmentVariable("QUAY_ANDROID_KEYSTORE")
val releaseKeystorePassword = providers.environmentVariable("QUAY_ANDROID_KEYSTORE_PASSWORD")

android {
    namespace = "io.github.bierdav.quay"

    defaultConfig {
        applicationId = "io.github.bierdav.quay"
        versionCode =
            if (branchKey.isPresent) {
                2_000_000_000
            } else {
                quayVersion.map { it.substringAfterLast('.').toInt() }.getOrElse(2)
            }
        versionName = quayVersion.getOrElse("0.1.0-dev")
        manifestPlaceholders["quayServer"] = quayServerUrl.get()
        if (overdubbed) {
            // What the manifest of Overdub's Android library needs of builds that do not update themselves.
            for (name in listOf("Key", "Channel", "Server", "Mode", "TrackKey", "Migrations", "Path")) {
                manifestPlaceholders["overdubApk$name"] = ""
            }
            manifestPlaceholders["overdubApkHost"] = "overdub.invalid"
            manifestPlaceholders["overdubApkTracks"] = "false"
        }
    }

    signingConfigs {
        if (releaseKeystore.isPresent) {
            create("release") {
                storeFile = file(releaseKeystore.get())
                storePassword = releaseKeystorePassword.get()
                keyAlias = "quay"
                keyPassword = releaseKeystorePassword.get()
            }
        }
    }

    // Live previews bring their network library for every platform. No phone or TV runs these, and each has megabytes.
    packaging {
        resources.excludes += listOf("darwin-*/**", "linux-*/**", "win32-*/**")
        jniLibs.excludes += listOf("lib/x86/libiroh_ffi.so", "lib/x86_64/libiroh_ffi.so")
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
}

if (updatesItself) {
    apply(
        plugin =
            libs.plugins.overdub.apk
                .get()
                .pluginId,
    )
    configure<at.quickme.overdub.gradle.ApkExtension> {
        buildTypes.set(setOf("release"))
        server.set("https://overdub.quickme.at/quay")
        publicKey.set(overdubPublicKey)
        trackKey.set(branchKey)
        // No build opens the data of one with a newer Room schema.
        val schemas = rootDir.resolve("core/data/schemas/quay.data.db.QuayDatabase").listFiles().orEmpty()
        dataVersions.put("room", schemas.maxOf { it.nameWithoutExtension.toLong() })
    }
}

dependencies {
    implementation(project(":app:shared"))
}
