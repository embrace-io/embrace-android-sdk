package io.embrace.android.gradle.plugin.config.variant

import io.embrace.android.gradle.fakes.FakeConfigFileDirectory
import io.embrace.android.gradle.plugin.model.AndroidCompactedVariantData
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.nio.file.Files
import kotlin.io.path.pathString

/**
 * Red-team reproduction for F16. Belongs at
 * embrace-gradle-plugin/src/test/java/io/embrace/android/gradle/plugin/config/variant/RedTeamRemovedConfigKeysTest.kt
 * Not run by `verify`: run with `./gradlew :embrace-gradle-plugin:test`.
 */
class RedTeamRemovedConfigKeysTest {

    @Test
    fun `F16 a config file with networking keys that were valid at 9_5_0 still builds`() {
        val temp = Files.createTempDirectory("redteam-f16")
        Files.createDirectories(temp.resolve("src"))
        val projectDirectory = FakeConfigFileDirectory(temp.pathString, true).apply {
            subDirectoriesWithConfigFiles.add("src")
        }
        try {
            temp.resolve("src").resolve("embrace-config.json").toFile().writeText(
                """
                {
                  "app_id": "abcde",
                  "api_token": "12345678901234567890123456789012",
                  "sdk_config": {
                    "networking": {
                      "enable_native_monitoring": true,
                      "capture_request_content_length": true
                    }
                  }
                }
                """.trimIndent()
            )
            val config = buildVariantConfig(
                AndroidCompactedVariantData(
                    name = "variant-name",
                    flavorName = "flavor-name",
                    buildTypeName = "buildType-name",
                    isBuildTypeDebuggable = false,
                    productFlavors = emptyList(),
                    sourceMapPath = "source",
                ),
                projectDirectory,
                listOf(VariantConfigurationFileFinder(projectDirectory, listOf("src"))),
            )
            assertNotNull(config)
        } finally {
            temp.toFile().deleteRecursively()
        }
    }
}
