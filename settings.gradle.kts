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
    }
}

rootProject.name = "Zilch"
include(":app-ui")
include(":anonsurf-engine")
include(":crypto-engine")
include(":ble-mesh")
include(":mail-engine")
