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

// One version catalog for every watch app.
dependencyResolutionManagement.versionCatalogs { create("libs") { from(files("../common/gradle/libs.versions.toml")) } }

rootProject.name = "ThermoTile"
include(":app")
// Shared TileHostActivity (devtools/wear/metatile/docs/plan.md): shows this app's tile full-screen for the meta tile.
include(":tilehost")
project(":tilehost").projectDir = file("../metatile/tilehost")
// Shared HaClient, PerfLog and the version catalog (devtools/wear/common, README.md there).
include(":common")
project(":common").projectDir = file("../common")
