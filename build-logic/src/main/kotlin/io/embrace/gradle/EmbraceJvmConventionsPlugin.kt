package io.embrace.gradle

import findLibrary
import findVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import testForkCount
import testTaskTimeout

class EmbraceJvmConventionsPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        project.pluginManager.apply("org.jetbrains.kotlin.jvm")
        project.pluginManager.apply(EmbraceCommonConventionsPlugin::class.java)
        project.dependencies.add("testImplementation", project.findLibrary("junit"))
        configureKotlin(project)
        configureTests(project)
    }

    private fun configureKotlin(project: Project) {
        val minKotlinVersion = KotlinVersion.KOTLIN_2_2
        project.extensions.configure(KotlinJvmProjectExtension::class.java) {
            compilerOptions {
                apiVersion.set(minKotlinVersion)
                languageVersion.set(minKotlinVersion)
                jvmTarget.set(JvmTarget.JVM_11)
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
            coreLibrariesVersion = project.findVersion("kotlinCoreLibrariesVersion")
        }
    }

    private fun configureTests(project: Project) {
        val forkCount = project.testForkCount()
        project.tasks.withType(Test::class.java).configureEach {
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
            timeout.set(project.testTaskTimeout())
        }
    }
}
