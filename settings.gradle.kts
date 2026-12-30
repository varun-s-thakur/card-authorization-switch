pluginManagement { includeBuild("build-logic") }

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories { mavenCentral() }
}

rootProject.name = "card-authorization-switch"

include("iso", "switch", "issuer-sim", "acquirer-sim", "admin")
