plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.detekt)
}

dependencies {
    compileOnly(libs.detekt.api)
    testImplementation(libs.detekt.test)
    testImplementation(kotlin("test"))
    detektPlugins(files(tasks.jar))
}

// One pass over production sources, including the TV's CLR host and Overdub code outside Gradle's usual source sets.
detekt {
    disableDefaultRuleSets.set(true)
    config.setFrom("detekt.yml")
    source.setFrom(
        rootProject.fileTree(".") {
            include("*/*/src/*/kotlin/**/*.kt")
            exclude("*/*/src/test/**", "*/*/src/*Test/**")
            include("app/tizen/clrMain/kotlin/**/*.kt", "app/tizen/app/scene/**/*.kt")
        },
    )
}
