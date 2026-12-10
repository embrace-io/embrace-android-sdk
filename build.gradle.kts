import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension

plugins {
    // puts build-logic, and the Gradle plugins it depends on, on the root classpath that every project inherits
    id("embrace-common-conventions") apply false
    alias(libs.plugins.google.ksp) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.dokka)
}

group = "io.embrace"
version = project.version

val koverEnabled = koverEnabled()
val coveredProjects = subprojects.filter { it.hasCoverage() }.map { it.path }

if (koverEnabled) {
    apply(plugin = "org.jetbrains.kotlinx.kover")
    configure<KoverProjectExtension> {
        reports {
            filters {
                excludes {
                    androidGeneratedClasses()
                    classes("*.BuildConfig")
                }
            }
        }
    }
    dependencies {
        coveredProjects.forEach { "kover"(project(it)) }
    }
}

tasks.register("verify") {
    group = "verification"
    description = "Runs static analysis and unit tests, with one Gradle plugin integration test as a sanity check."
    val pluginIntegrationTests = ":embrace-gradle-plugin-integration-tests"
    dependsOn(subprojects.filter { it.path != pluginIntegrationTests }.map { "${it.path}:check" })
    dependsOn(gradle.includedBuild("build-logic").task(":check"))
    dependsOn("$pluginIntegrationTests:detekt", "$pluginIntegrationTests:validatePlugins", "$pluginIntegrationTests:sanityTest")
}

tasks.register("ciBuild") {
    group = "verification"
    description = "Runs everything the CI build job checks. CI adds the -x exclusions and -Pembrace.coverage."
    dependsOn(":build", subprojects.map { "${it.path}:build" })
    if (koverEnabled) {
        dependsOn(":koverXmlReport")
        dependsOn(coveredProjects.map { "$it:koverXmlReport" })
    }
    dependsOn(
        ":embrace-microbenchmark:compileReleaseAndroidTestKotlin",
        ":embrace-macrobenchmark:compileBenchmarkKotlin",
        ":embrace-macrobenchmark-app:compileBenchmarkKotlin",
    )
    // These apps keep lint out of `check` because it runs lintAnalyzeRelease on every library.
    dependsOn(":embrace-minified-test-app:lint", ":embrace-microbenchmark:lint", ":embrace-macrobenchmark-app:lint")
}

dependencies {
    dokka(project(":embrace-android-api"))
    dokka(project(":embrace-android-sdk"))
    dokka(project(":embrace-android-otel-java"))
}
