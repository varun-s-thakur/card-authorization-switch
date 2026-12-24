plugins {
    id("cardswitch.java-conventions")
    application
}

dependencies {
    implementation(project(":iso"))
    // Only for the end-to-end test, which runs against the real switch.
    testImplementation(project(":switch"))
}

application { mainClass = "cardswitch.acquirer.AcquirerSimMain" }
