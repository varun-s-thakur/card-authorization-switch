plugins {
    id("cardswitch.java-conventions")
    application
}

dependencies { implementation(project(":iso")) }

application { mainClass = "cardswitch.acquirer.AcquirerSimMain" }
