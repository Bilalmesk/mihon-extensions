pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

rootProject.name = "mihon-extensions"

include(":extensions:unimanga")
include(":extensions:mangarabi")
include(":extensions:mangarabia")
include(":extensions:mangacool")
include(":extensions:prochan")
include(":extensions:azora")
include(":extensions:mangaswat")
include(":extensions:teamx")
