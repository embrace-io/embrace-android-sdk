import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    kotlin("jvm")
    id("embrace-common-conventions")
}

dependencies {
    add("testImplementation", project.findLibrary("junit"))
}

val target = JvmTarget.JVM_11
val coreLibrariesVersion = project.findVersion("kotlinCoreLibrariesVersion")
val minKotlinVersion = KotlinVersion.KOTLIN_2_2

kotlin.compilerOptions {
    apiVersion.set(minKotlinVersion)
    languageVersion.set(minKotlinVersion)
    jvmTarget.set(target)
    allWarningsAsErrors.set(true)
    // Kotlin 2.5 deprecates language version 2.2; keep it so consumers on Kotlin 2.2 stay supported.
    freeCompilerArgs.add("-Xsuppress-version-warnings")
    if (project.findProperty("io.opentelemetry.kotlin.optIn") == "true") {
        optIn.add("io.opentelemetry.kotlin.ExperimentalApi")
    }
    if (project.findProperty("io.opentelemetry.kotlin.semconv.optIn") == "true") {
        optIn.add("io.opentelemetry.kotlin.semconv.IncubatingApi")
    }
    if (project.findProperty("io.embrace.android.embracesdk.semconv.optIn") == "true") {
        optIn.add("io.embrace.android.embracesdk.semconv.ExperimentalSemconv")
    }
}
kotlin.coreLibrariesVersion = coreLibrariesVersion

val forkCount = project.testForkCount()

project.tasks.withType<Test>().configureEach {
    testLogging {
        exceptionFormat = TestExceptionFormat.FULL
        // CI runs with --warn, so failures must also be logged at warn level to appear in the output
        warn {
            events(TestLogEvent.FAILED)
            exceptionFormat = TestExceptionFormat.FULL
        }
    }
    maxParallelForks = forkCount
    // Test forks are short-lived, so C2 compilation costs more than it saves
    jvmArgs("-XX:TieredStopAtLevel=1")
    // Avoids a JVM warning per test fork when mockk's agent appends to the bootstrap classpath
    jvmArgs("-Xshare:off")
    timeout.set(testTaskTimeout())
}
