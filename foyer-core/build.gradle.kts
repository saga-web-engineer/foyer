plugins {
    id("foyer.published-library")
}

mavenPublishing {
    pom {
        name = "foyer-core"
        description = "部屋 = 1 コルーチンの Actor として WebSocket ルームを管理する、依存の少ない Kotlin ライブラリ"
    }
}

dependencies {
    // Ktor も直列化も足さない
    api(libs.kotlinx.coroutines.core)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}
