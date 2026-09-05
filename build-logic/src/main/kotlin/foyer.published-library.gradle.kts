import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.SourcesJar

plugins {
    id("com.vanniktech.maven.publish")
}

// renaming this breaks includeBuild's dependency substitution
mavenPublishing {
    coordinates(
        project.property("GROUP") as String,
        project.name,
        project.property("VERSION_NAME") as String,
    )
    configure(KotlinJvm(javadocJar = JavadocJar.Empty(), sourcesJar = SourcesJar.Sources()))
    publishToMavenCentral()
    signAllPublications()
}
