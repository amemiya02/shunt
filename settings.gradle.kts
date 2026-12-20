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
rootProject.name = "Shunt"
include(
    ":app",
    ":core:model",
    ":core:data",
    ":core:system",
    ":core:ui",
    ":engine:api",
    ":engine:http",
    ":engine:torrent",
    ":feature:downloads",
    ":feature:intake",
    ":feature:settings",
)
