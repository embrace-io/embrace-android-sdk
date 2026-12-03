package io.embrace.android.gradle.plugin.config

import io.embrace.bytecode.config.model.AppStateLocalConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Keeps the published schema of the config file in step with what the plugin accepts, where the two name the same
 * fixed values: a file that the schema passes must not then fail the build.
 */
class ConfigSchemaTest {

    @Test
    fun `schema lists exactly the app state rendering values that the plugin accepts`() {
        val rendering = schema().at("properties", "sdk_config", "properties", "app_state", "properties", "rendering")
        val listed = rendering.getValue("enum").jsonArray.map { it.jsonPrimitive.content }

        assertEquals(AppStateLocalConfig.Rendering.values().map { it.text }, listed)
    }

    private fun JsonObject.at(vararg path: String): JsonObject = path.fold(this) { node, key -> node.getValue(key).jsonObject }

    /** The schema at the repository's root, found from wherever the tests are run. */
    private fun schema(): JsonObject {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, SCHEMA_FILE_NAME) }
            .first { it.isFile }
        return Json.parseToJsonElement(file.readText()).jsonObject
    }

    private companion object {
        const val SCHEMA_FILE_NAME = "embrace-config-schema.json"
    }
}
