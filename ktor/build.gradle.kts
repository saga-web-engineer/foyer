dependencies {
    // 利用者が RoomHandler や Member に直接触れるため api にする。
    // implementation にすると利用側のコンパイルが型解決に失敗する
    api(project(":core"))
    implementation(ktorLibs.server.core)
    implementation(ktorLibs.server.websockets)

    testImplementation(kotlin("test"))
    testImplementation(ktorLibs.server.testHost)
    testImplementation(ktorLibs.client.websockets)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}
