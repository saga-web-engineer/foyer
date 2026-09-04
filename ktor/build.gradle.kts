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
    // 利用者が RoomHandler や Member に直接触れるため api にする。
    // implementation にすると利用側のコンパイルが型解決に失敗する
    api(project(":foyer-core"))
    implementation(ktorLibs.server.core)
    implementation(ktorLibs.server.websockets)
    // WebsocketConverterNotFoundException を名指しで捕まえるため。
    // io.ktor:ktor-serialization は WebsocketContentConverter を定義する基盤モジュールで、
    // kotlinx-serialization には依存しない（依存するのは ktor-serialization-kotlinx 系列）
    implementation(ktorLibs.serialization)

    testImplementation(kotlin("test"))
    testImplementation(ktorLibs.server.testHost)
    testImplementation(ktorLibs.client.websockets)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}
