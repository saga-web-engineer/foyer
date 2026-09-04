pluginManagement {
    // 公開規約の convention plugin を composite build として取り込む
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

// Gradle の名前は artifactId と揃える。composite build（includeBuild）の依存置換は
// `group:project.name` で照合されるため、ここが ":core" のままだと利用側が
// "io.github.saga-web-engineer:foyer-core" と書いても置換されず、Maven Central を見に行ってしまう。
// ディレクトリ名は core/ ktor/ のまま、Gradle 上の名前だけを付け替える
include(":foyer-core", ":foyer-ktor")
project(":foyer-core").projectDir = file("core")
project(":foyer-ktor").projectDir = file("ktor")
