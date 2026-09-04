import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.SourcesJar

plugins {
    id("com.vanniktech.maven.publish")
}

// 公開規約はここに 1 回だけ書き、各モジュールが適用する。
// artifactId は Gradle のプロジェクト名をそのまま使う（:foyer-core → foyer-core）ので、
// モジュール側の記述は POM の name と description だけで済む。
// ここで接頭辞を足して名前を作り替えないこと。composite build の依存置換は `group:project.name` で
// 照合されるため、artifactId とプロジェクト名がずれると置換が効かなくなる
mavenPublishing {
    coordinates(
        project.property("GROUP") as String,
        project.name,
        project.property("VERSION_NAME") as String,
    )
    // javadoc jar は Central の検証を通すために必要なだけなので中身は空にする。
    // sourcesJar の Boolean 版は 0.37.0 で非推奨なので SourcesJar を渡す
    configure(KotlinJvm(javadocJar = JavadocJar.Empty(), sourcesJar = SourcesJar.Sources()))
    publishToMavenCentral()
    signAllPublications()
}
