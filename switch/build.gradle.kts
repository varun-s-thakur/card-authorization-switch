plugins {
    id("cardswitch.java-conventions")
    id("cardswitch.integration-test")
    application
    // A database, keys and a running switch for the tests here and in `acquirer-sim`.
    `java-test-fixtures`
}

dependencies {
    implementation(project(":iso"))
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.flyway.core)
    implementation(libs.micrometer.prometheus)
    runtimeOnly(libs.flyway.postgresql)
    // HikariCP and Flyway log through SLF4J: this sends their lines to our log (design section 9).
    runtimeOnly(libs.slf4j.jdk14)
    testImplementation(testFixtures(project(":iso")))
    // The fixtures hand out the container's type.
    testFixturesApi(libs.testcontainers.postgresql)
}

application { mainClass = "cardswitch.server.SwitchMain" }

// MonitoringTest and ConsoleReaderTest read these. Without this Gradle would not run it again after a change to them.
tasks.integrationTest {
    inputs.dir(rootProject.file("monitoring"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(rootProject.file("admin/db"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("compose.yaml"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
