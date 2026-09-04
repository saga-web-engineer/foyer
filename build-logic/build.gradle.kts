plugins {
    `kotlin-dsl`
}

dependencies {
    // 公開規約の convention plugin が使う。バージョンはここだけで管理する
    implementation("com.vanniktech:gradle-maven-publish-plugin:0.37.0")
}
