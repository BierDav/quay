import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.targets.wasm.binaryen.BinaryenEnvSpec
import org.jetbrains.kotlin.gradle.targets.wasm.binaryen.BinaryenPlugin
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsRootPlugin
import org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnPlugin
import org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnRootEnvSpec

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.room) apply false
    alias(libs.plugins.openapi.generator) apply false
    alias(libs.plugins.nucleus) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.spotless) apply false
    alias(libs.plugins.schmaeh) apply false
    alias(libs.plugins.overdub) apply false
    alias(libs.plugins.overdub.apk) apply false
}

// Resolve Node.js, Yarn and Binaryen through the settings repositories instead of project repositories.
plugins.withType<WasmNodeJsRootPlugin> {
    the<WasmNodeJsEnvSpec>().downloadBaseUrl.set(null as String?)
}
plugins.withType<WasmYarnPlugin> {
    the<WasmYarnRootEnvSpec>().downloadBaseUrl.set(null as String?)
}
allprojects {
    plugins.withType<BinaryenPlugin> {
        the<BinaryenEnvSpec>().downloadBaseUrl.set(null as String?)
    }
    // CI keeps only the log, so a failed test has to say there what went wrong and where.
    tasks.withType<AbstractTestTask>().configureEach {
        testLogging.exceptionFormat = TestExceptionFormat.FULL
    }
}
