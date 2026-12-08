@file:Suppress("UnstableApiUsage")

pluginManagement {
    includeBuild("gradle/build-logic")
    repositories {
        google()
        // Google-hosted Maven Central mirror reduces failures from Maven Central 429s in CI.
        maven {
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Keep Maven Central as fallback if the mirror is temporarily unavailable.
        maven {
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}

rootProject.name = "SlayTheAmethyst"
include(":app")
// Download-only Godot engine container; never a launcher dependency.
include(":godot-runtime")
include(":macrobenchmark")
include(":boot-bridge")
include(":game-probe")
include(":arthas-bridge")
include(":mods:amethyst-runtime-compat")
include(":mods:amethyst-floating-tools")
include(":mods:ram-saver")
include(":mods:amethyst-frame-probe")
include(":patches:gdx-patch")
include(":tools:steam-cloud-spike")
include(":tools:workshop-agent")
include(":workshop-core")
include(":steam-protocol")
include(":lan-core")
// Offline archive delta tools; deliberately not app dependencies.
include(":archive-delta-core")
include(":archive-delta-generator")
// Isolated IO architecture scaffolds; deliberately not app dependencies yet.
include(":io-task-manager")
include(":download-core")
include(":delta-core")
// Standalone algorithm experiment; never a launcher dependency.
include(":tools:delta-benchmark")
