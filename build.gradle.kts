import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.ktlint) apply false
}

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "org.jlleitschuh.gradle.ktlint")

    // gradle.properties を単一の出所にする。Task 10 の publish 設定も同じ値を読む
    group = property("GROUP") as String
    version = property("VERSION_NAME") as String

    extensions.configure<KotlinJvmProjectExtension> {
        jvmToolchain(25)
        // 公開ライブラリなので、公開 API に明示的な可視性と戻り値型を強制する。
        // explicitApi() は compilerOptions の中ではなく拡張直下のメソッド
        explicitApi()
        compilerOptions {
            // ビルドは JDK 25 で行うが、利用者を JVM 25 に縛らない
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    // toolchain と java { targetCompatibility } の併用は Gradle が JVM ターゲットの不一致として
    // 弾くことがある。Java ソースは無いが、Kotlin の jvmTarget と揃えるために release を使う
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(17)
    }
}
