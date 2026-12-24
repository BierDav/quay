allprojects {
    if (path == ":ui:shared") {
        afterEvaluate {
            tasks.register("printTestClasspath") {
                val t = tasks.named<Test>("jvmTest")
                dependsOn("jvmTestClasses")
                doLast { File(System.getenv("CP_OUT")).writeText(t.get().classpath.files.filter { it.exists() }.joinToString("\n") + "\n") }
            }
        }
    }
}
