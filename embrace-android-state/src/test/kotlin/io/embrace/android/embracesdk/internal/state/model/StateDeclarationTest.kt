package io.embrace.android.embracesdk.internal.state.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateDeclarationTest {

    @Test
    fun `accepts names of ascii lowercase alphanumerics and hyphen within the length bounds`() {
        assertTrue(declaration(name = "screen-automatic").hasValidName)
        assertTrue(declaration(name = "a").hasValidName)
        assertTrue(declaration(name = "state-2").hasValidName)
        assertTrue(declaration(name = "a".repeat(100)).hasValidName)
    }

    @Test
    fun `any other name is invalid`() {
        listOf("", "a".repeat(101), "Network", "net work", "net.work", "net_work", "réseau").forEach { name ->
            assertFalse(name, declaration(name = name).hasValidName)
        }
    }

    @Test
    fun `a limit below zero becomes zero`() {
        assertEquals(0, declaration(changeLimit = -5).changeLimit)
        assertEquals(1000, declaration(changeLimit = 1000).changeLimit)
    }

    @Test
    fun `keys under either state stem or equal to one are left out before the first seven are kept`() {
        val declared = listOf(
            "emb.app.state.new_value",
            "emb.app.state.",
            "emb.app.state",
            "emb.state.initial_value",
            "emb.state.",
            "emb.state",
            "one", "two", "three", "four", "five", "six", "seven", "eight",
        )
        assertEquals(
            listOf("one", "two", "three", "four", "five", "six", "seven"),
            declaration(attributeKeys = declared).attributeKeys,
        )
    }

    @Test
    fun `blank keys and repeated keys are left out`() {
        assertEquals(
            listOf("first", "second"),
            declaration(attributeKeys = listOf("", "   ", "first", "second", "first")).attributeKeys,
        )
    }

    @Test
    fun `two keys equal up to the cut count as one key`() {
        val head = "k".repeat(1000)
        val kept = declaration(attributeKeys = listOf(head + "x", head + "y", "other")).attributeKeys
        assertEquals(listOf("k".repeat(997) + "...", "other"), kept)
    }

    @Test
    fun `keys that the replay overrides on events remain declarable`() {
        val keys = listOf("emb.type", "emb.entity.type", "emb.entity.id", "log.record.uid")
        assertEquals(keys, declaration(attributeKeys = keys).attributeKeys)
    }

    private fun declaration(
        name: String = "test-state",
        changeLimit: Int = 100,
        attributeKeys: List<String> = emptyList(),
    ) = StateDeclaration(name, changeLimit, attributeKeys, hostedReports = null)
}
