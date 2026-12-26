pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

// Auto-provision a JDK for the Java and Kotlin toolchains. This machine only has JREs (no javac),
// and AGP 8.13+ and Gradle 8.14+ eagerly require a compiler even for source-less Java tasks.
// Version 1.0.0 no longer references JvmVendorSpec.IBM_SEMERU, so the launcher JVM may be newer
// than the toolchain. Version 0.8.0 crashed on Gradle 9.4 with any non-21 launcher JDK.
plugins { id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Wear-for-AnkiDroid"
include(":phone")
include(":wear")
include(":ankidroid-provider")
include(":anki-collection")
include(":architecture")
