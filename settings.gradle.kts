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
rootProject.name = "GespraechsAnteil"
include(":app")      // Gesprächsanteil
include(":licht")    // Licht lokal – Tuya-Lampen ohne Cloud steuern
include(":tuya")     // lokales Tuya-Protokoll (reine Kotlin-Bibliothek)
