import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// The digest engine of the Python server (listener/), ported to Kotlin so that the phone can make digests
// by itself: reading a capture, the analysis pipeline, the Claude calls and the speech text. Plain Kotlin
// with no Android code, so its tests run on any JVM. The tests compare it with the Python code through
// fixtures that tools/kotlin_parity.py writes (see digest/README.md).

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        optIn.add("kotlinx.serialization.ExperimentalSerializationApi")
    }
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.anthropic.java)

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
}

tasks.test {
    // The repository root: the tests read the parity fixtures and evals/golden from it.
    systemProperty("repo.dir", rootProject.file("..").absolutePath)
}
