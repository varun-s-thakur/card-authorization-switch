// The read-only API of the ops console (docs/design.md section 46). The only module with Spring, and
// it depends on no module of ours.
plugins {
    id("cardswitch.java-conventions")
    id("cardswitch.integration-test")
    application
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.jdbc)
    runtimeOnly(libs.postgresql)
    testImplementation(libs.testcontainers.postgresql)
    // The migrations of the switch make the database of a test, read from its folder.
    testImplementation(libs.flyway.core)
    testRuntimeOnly(libs.flyway.postgresql)
    testImplementation(libs.postgresql)
    testImplementation(libs.json.schema.validator)
    testImplementation(libs.jackson.dataformat.yaml)
}

application { mainClass = "cardswitch.admin.AdminMain" }

// The tests read these. Without this Gradle would not run them again after a change to them.
tasks.withType<Test>().configureEach {
    inputs.file(rootProject.file("admin/openapi.yaml"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("compose.yaml")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("Dockerfile")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(rootProject.file("admin/db"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(rootProject.file("switch/src/main/resources/db/migration"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
