plugins {
    alias(libs.plugins.quay.kmp.library)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

kotlin {
    android {
        namespace = "io.github.bierdav.quay.core.data"
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":core:api"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.koin.core)
            implementation(libs.powersync.core)
            implementation(libs.sqlite.async)
            api(libs.paging.common)
            api(libs.room.runtime)
            implementation(libs.room.paging)
        }
        // PowerSync works on Room's connections there; the browser's are the SQLite worker's (wasmJsMain).
        val nonWebMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                implementation(libs.powersync.room)
            }
        }
        androidMain {
            dependsOn(nonWebMain)
        }
        jvmMain {
            dependsOn(nonWebMain)
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
            implementation(libs.paging.testing)
            implementation(libs.turbine)
        }
    }
}

dependencies {
    listOf("kspJvm", "kspAndroid", "kspWasmJs").forEach { add(it, libs.room.compiler) }
}

room3 {
    schemaDirectory("$projectDir/schemas")
}
