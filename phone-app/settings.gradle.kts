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
        // Kadb's pairing code depends on spake2-java, published only there.
        maven {
            url = uri("https://jitpack.io")
            content { includeGroup("com.github.Flyfish233") }
        }
    }
}
rootProject.name = "S1Scope"
include(":app")

// Shared JVM record-format/protocol code (sibling repository of s1scope-mobile).
includeBuild("../../s1scope-protocol")
