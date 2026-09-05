plugins {
    id("foyer.published-library")
}

mavenPublishing {
    pom {
        name = "foyer-ktor"
        description = "foyer-core を Ktor の WebSocket ルーティングに配線するアダプタ"
    }
}

dependencies {
    api(project(":foyer-core"))
    implementation(ktorLibs.server.core)
    implementation(ktorLibs.server.websockets)
    // for WebsocketConverterNotFoundException; not kotlinx-serialization
    implementation(ktorLibs.serialization)

    testImplementation(kotlin("test"))
    testImplementation(ktorLibs.server.testHost)
    testImplementation(ktorLibs.client.websockets)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}
