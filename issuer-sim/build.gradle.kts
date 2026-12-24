plugins {
    id("cardswitch.java-conventions")
    application
}

dependencies {
    implementation(project(":iso"))
    testImplementation(testFixtures(project(":iso")))
}

application { mainClass = "cardswitch.issuer.IssuerSimMain" }
