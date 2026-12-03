package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Test

internal class StateDeclarationTest {

    @Test
    fun `declaration filters reserved blank and duplicate keys then caps the count`() {
        val longKey = "k".repeat(StateLimits.MAX_ATTRIBUTE_KEY_LENGTH + 1)
        val declaration = StateDeclaration(
            name = "screen-automatic",
            changeLimit = -5,
            attributeKeys = listOf(
                "emb.app.state.new_value",
                "emb.app.state.",
                "emb.app.state",
                "emb.state.new_value",
                "emb.state.",
                "emb.state",
                "",
                "   ",
                "\t\n ",
                // still blank where the cut would end it in a mark
                " ".repeat(StateLimits.MAX_ATTRIBUTE_KEY_LENGTH + 1),
                "one",
                "one",
                // one key once both are cut
                longKey + "a",
                longKey + "b",
                "emb.type",
                "emb.states",
                "four",
                "five",
                "six",
                "seven",
                "eight",
            ),
            hostedReports = null,
        )

        assertEquals(0, declaration.changeLimit)
        assertEquals(
            listOf(
                "one",
                "k".repeat(StateLimits.MAX_ATTRIBUTE_KEY_LENGTH - 3) + "...",
                "emb.type",
                "emb.states",
                "four",
                "five",
                "six",
            ),
            declaration.attributeKeys,
        )
        assertEquals(StateLimits.MAX_ATTRIBUTE_KEYS, declaration.attributeKeys.size)
        assertEquals("emb.app.state.value.screen-automatic", declaration.valueKey)
        assertEquals("emb.app.state.value_type.screen-automatic", declaration.valueTypeKey)
    }
}
