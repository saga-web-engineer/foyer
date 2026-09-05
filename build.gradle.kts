import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.ktlint) apply false
}

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "org.jlleitschuh.gradle.ktlint")

    group = property("GROUP") as String
    version = property("VERSION_NAME") as String

    extensions.configure<KotlinJvmProjectExtension> {
        jvmToolchain(25)
        explicitApi()
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    // must match the toolchain or the compiler rejects it
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(17)
    }
}
