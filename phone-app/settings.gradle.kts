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
rootProject.name = "S1Scope"
include(":app")

// Shared JVM record-format/protocol code (sibling repository of s1scope-mobile).
includeBuild("../../s1scope-protocol")
