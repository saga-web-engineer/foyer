plugins {
    id("foyer.published-library")
}

mavenPublishing {
    pom {
        name = "foyer-core"
        description =
            "Room management for Kotlin servers. One room is one coroutine, so you write no locks."
    }
}

dependencies {
    // no Ktor, no serialization
    api(libs.kotlinx.coroutines.core)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}
