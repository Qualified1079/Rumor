plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.22" apply false
    id("org.jetbrains.kotlin.jvm") version "1.9.22" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "1.9.22" apply false
    id("com.google.devtools.ksp") version "1.9.22-1.0.17" apply false
    // Mutation testing (build-time only, never in the APK): automates the
    // "disable the guard, confirm a test fails" teeth check. See :core.
    id("info.solidsoft.pitest") version "1.15.0" apply false
}

// A CI failure must say what failed: the default log line is only
// "AssertionError at Foo.kt:39", and a flake that never reproduces locally
// leaves nothing else to read.
subprojects {
    tasks.withType<Test>().configureEach {
        testLogging {
            events("failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showCauses = true
            showStackTraces = true
        }
    }
}
