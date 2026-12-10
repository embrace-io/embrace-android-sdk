package io.embrace.gradle

import findLibrary
import findVersion
import hasCoverage
import io.gitlab.arturbosch.detekt.Detekt
import io.gitlab.arturbosch.detekt.DetektCreateBaselineTask
import io.gitlab.arturbosch.detekt.extensions.DetektExtension
import koverEnabled
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.compile.JavaCompile

class EmbraceCommonConventionsPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        project.pluginManager.apply("io.gitlab.arturbosch.detekt")

        // the root project merges these modules' coverage
        if (project.koverEnabled() && project.hasCoverage()) {
            project.pluginManager.apply("org.jetbrains.kotlinx.kover")
        }

        val target = project.findVersion("jvmTargetCompatibility")
        configureDetekt(project, target)
        configureJavaCompile(project, target)
    }

    private fun configureDetekt(project: Project, target: String) {
        project.extensions.configure(DetektExtension::class.java) {
            buildUponDefaultConfig = true
            autoCorrect = true
            parallel = true
            config.from(project.files("${project.rootDir}/config/detekt/detekt.yml"))
            baseline = project.file("${project.projectDir}/config/detekt/baseline.xml")
        }
        project.tasks.withType(Detekt::class.java).configureEach {
            jvmTarget = target
            reports {
                html.required.set(false)
                xml.required.set(false)
            }
        }
        project.tasks.withType(DetektCreateBaselineTask::class.java).configureEach {
            jvmTarget = target
        }
        project.dependencies.add("detektPlugins", project.findLibrary("detekt-formatting"))
    }

    private fun configureJavaCompile(project: Project, target: String) {
        project.tasks.withType(JavaCompile::class.java).configureEach {
            options.compilerArgs.addAll(listOf("-Xlint:unchecked", "-Xlint:deprecation"))
            sourceCompatibility = target
            targetCompatibility = target
        }
    }
}
