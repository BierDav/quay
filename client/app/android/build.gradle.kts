plugins {
    alias(libs.plugins.quay.android.application)
    alias(libs.plugins.overdub.apk) apply false
}

val quayServerUrl = providers.gradleProperty("quayServerUrl").orElse("")

// CI release builds pass -Pquay.version=0.1.<run number>.
val quayVersion = providers.gradleProperty("quay.version")

// The release key lives in CI secrets (and the owner's keychain). Without it a release build stays unsigned.
val releaseKeystore = providers.environmentVariable("QUAY_ANDROID_KEYSTORE")
val releaseKeystorePassword = providers.environmentVariable("QUAY_ANDROID_KEYSTORE_PASSWORD")

android {
    namespace = "io.github.bierdav.quay"

    defaultConfig {
        applicationId = "io.github.bierdav.quay"
        // One for ever, so that releases and the builds of branches can replace each other. Android never lets anybody go
        // back to a lower one.
        versionCode = 2_000_000_000
        versionName = quayVersion.getOrElse("0.1.0-dev")
        manifestPlaceholders["quayServer"] = quayServerUrl.get()
        if (overdubbed) {
            // What the manifest of Overdub's Android library needs of debug builds, which do not update themselves.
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

// Releases install newer ones and the builds of branches from the server.
if (overdubbed) {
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
        // For the builds of branches, which the server signs. `overdub track setup` has printed it.
        trackKey.set("BEDE1BF/NnlyNT5N11ldYv1AtmP1Fy3FztLyXGMRQ3OhfA+N4UKir4y7CegxsOwKaou98Qe0zvwhH0mcbMDXJqo=")
        // No build opens the data of one with a newer Room schema.
        val schemas = rootDir.resolve("core/data/schemas/quay.data.db.QuayDatabase").listFiles().orEmpty()
        dataVersions.put("room", schemas.maxOf { it.nameWithoutExtension.toLong() })
    }
}

dependencies {
    implementation(project(":app:shared"))
}
