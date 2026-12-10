import io.embrace.gradle.EmbraceJvmConventionsPlugin
import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension

apply<EmbraceJvmConventionsPlugin>()
apply(plugin = "embrace-publishing-conventions")

// Kover is only applied on CI, by EmbraceCommonConventionsPlugin
pluginManager.withPlugin("org.jetbrains.kotlinx.kover") {
    configure<KoverProjectExtension> {
        currentProject {
            instrumentation {
                // Kover's agent slows tests - only attach when coverage is requested
                disabledForAll.set(!providers.gradleProperty("embrace.coverage").isPresent)
            }
        }
    }
}
