import org.gradle.api.Project

/**
 * Kover instruments every class in every test JVM, so it is only applied on CI where coverage is reported.
 */
fun Project.koverEnabled(): Boolean = providers.environmentVariable("CI").isPresent

/**
 * Whether a module's coverage is reported and merged into the root report. Reads only the project's name, so the
 * root project can call it on subprojects under Isolated Projects.
 */
fun Project.hasCoverage(): Boolean =
    !name.contains("-test") && !name.contains("-fakes") && name !in KOVER_IGNORE_LIST

private val KOVER_IGNORE_LIST = setOf(
    "embrace-lint",
    "embrace-perfetto-analysis",
    "embrace-analysis-cli",
    "embrace-microbenchmark",
    "embrace-macrobenchmark",
    "embrace-macrobenchmark-app",
    "embrace-benchmark-common",
    "embrace-benchmark-endpoint",
    "embrace-apk-size",
)
