package io.embrace.android.embracesdk.internal.otel.sdk

import io.embrace.android.embracesdk.fakes.FakeAttributesMutator
import io.embrace.android.embracesdk.internal.otel.payload.toPayloadString
import org.junit.Assert.assertEquals
import org.junit.Test

internal class TypedAttributesTest {

    @Test
    fun `float is widened to a double that stringifies the same`() {
        val mutator = FakeAttributesMutator()
        listOf(1.1f, 1.0f, 0.1f, 0.001f, 1.0E-4f, 1.0E7f, 3.4028235E38f, -0.0f, Float.NaN).forEach { value ->
            mutator.setTypedAttribute("key", value)
            val stored = mutator.attributes["key"]
            assertEquals(Double::class, stored!!::class)
            assertEquals(value.toString(), stored.toPayloadString())
        }
    }
}
