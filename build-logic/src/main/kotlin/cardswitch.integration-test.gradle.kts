// The `integrationTest` source set: tests that need Docker (a real PostgreSQL), so that `test` stays
// quick. They may use the helpers of the unit tests. `check`, and so `build`, runs both.
plugins { java }

val integrationTest = sourceSets.create("integrationTest") {
    val used = sourceSets.main.get().output + sourceSets.test.get().output
    compileClasspath += used
    runtimeClasspath += used
}

configurations[integrationTest.implementationConfigurationName].extendsFrom(
    configurations.testImplementation.get()
)

configurations[integrationTest.runtimeOnlyConfigurationName].extendsFrom(
    configurations.testRuntimeOnly.get()
)

val integrationTestTask =
    tasks.register<Test>("integrationTest") {
        description = "Runs the tests that need Docker."
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        testClassesDirs = integrationTest.output.classesDirs
        classpath = integrationTest.runtimeClasspath
    }

tasks.check { dependsOn(integrationTestTask) }
