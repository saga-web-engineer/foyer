pluginManagement {
    includeBuild("build-logic")
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
    versionCatalogs {
        create("ktorLibs").from("io.ktor:ktor-version-catalog:3.5.0")
    }
}

rootProject.name = "foyer"

// includeBuild の依存置換は group:project.name で照合される
include(":foyer-core", ":foyer-ktor")
project(":foyer-core").projectDir = file("core")
project(":foyer-ktor").projectDir = file("ktor")
