plugins {
    id("cardswitch.java-conventions")
    id("cardswitch.integration-test")
    application
}

dependencies {
    implementation(project(":iso"))
    implementation(libs.hdrhistogram)
    // Only for the tests, which run against the real switch and the real issuer simulator.
    testImplementation(project(":switch"))
    testImplementation(project(":issuer-sim"))
    "integrationTestImplementation"(testFixtures(project(":switch")))
}

// The end-to-end test sets up the database with the script of the demo.
tasks.named<Test>("integrationTest") {
    inputs
        .file(rootProject.file("demo/routes.sql"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

application { mainClass = "cardswitch.acquirer.AcquirerSimMain" }
