plugins {
    id("cardswitch.java-conventions")
    application
}

// Tests that need Docker (a real PostgreSQL), so that `:switch:test` stays quick. They may use the
// helpers of the unit tests. `check`, and so `build`, runs both.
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

dependencies {
    implementation(project(":iso"))
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.flyway.core)
    runtimeOnly(libs.flyway.postgresql)
    // HikariCP and Flyway log through SLF4J: this sends their lines to our log (design section 9).
    runtimeOnly(libs.slf4j.jdk14)
    testImplementation(testFixtures(project(":iso")))
    "integrationTestImplementation"(libs.testcontainers.postgresql)
}

val integrationTestTask =
    tasks.register<Test>("integrationTest") {
        description = "Runs the tests that need Docker."
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        testClassesDirs = integrationTest.output.classesDirs
        classpath = integrationTest.runtimeClasspath
    }

tasks.check { dependsOn(integrationTestTask) }

application { mainClass = "cardswitch.server.SwitchMain" }
