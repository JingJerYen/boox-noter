// Pure Kotlin/JVM: geometry, stroke codec, erasing, scribble detection, undo.
// No Android dependency, so the algorithms are unit-tested on the JVM in seconds.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    // RecTest writes a fixture that tools/test_booxnoter_rec.py (run in CI) checks against.
    // Declared as an output so a test result restored from the build cache restores it too;
    // otherwise CI skips the tests when core is unchanged and the Python check finds nothing.
    outputs.dir(layout.buildDirectory.dir("rec-fixture"))
}
