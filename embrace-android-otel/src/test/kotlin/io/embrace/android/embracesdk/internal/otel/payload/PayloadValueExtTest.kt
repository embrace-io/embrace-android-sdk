package io.embrace.android.embracesdk.internal.otel.payload

import io.opentelemetry.kotlin.attributes.AnyValue
import org.junit.Assert.assertEquals
import org.junit.Test

internal class PayloadValueExtTest {

    @Test
    fun `payload string matches toString for every type the SDK produces`() {
        val values = listOf(
            "",
            "value",
            "null",
            true,
            false,
            0,
            42,
            -7,
            Int.MAX_VALUE,
            0L,
            42L,
            Long.MIN_VALUE,
            Long.MAX_VALUE,
            0.0,
            -0.0,
            1.0,
            1.5,
            0.001,
            1.0E-4,
            1.0E7,
            Double.MAX_VALUE,
            Double.NaN,
            Double.POSITIVE_INFINITY,
            emptyList<String>(),
            listOf("a", "b"),
            listOf(true, false),
            listOf(1, 2),
            listOf(1L, 2L),
            listOf(1.0, 2.5),
            listOf("a", 1L, null),
        )
        values.forEach { value ->
            assertEquals("Unexpected payload string for $value", value.toString(), value.toPayloadString())
        }
    }

    @Test
    fun `list elements are stringified by content`() {
        assertEquals("[[1, 2], [3]]", listOf(byteArrayOf(1, 2), byteArrayOf(3)).toPayloadString())
    }

    @Test
    fun `a list that contains itself is stringified as toString does`() {
        val list = mutableListOf<Any>("a")
        list.add(list)
        assertEquals("[a, (this Collection)]", list.toPayloadString())
        assertEquals(list.toString(), list.toPayloadString())
    }

    @Test
    fun `a list that contains itself through another list does not overflow the stack`() {
        val outer = mutableListOf<Any>(1)
        val inner = mutableListOf<Any>(2, outer)
        outer.add(inner)
        assertEquals("[1, [2, (this Collection)]]", outer.toPayloadString())
    }

    @Test
    fun `containers that contain themselves do not overflow the stack`() {
        val map = mutableMapOf<String, Any>()
        map["self"] = map
        assertEquals("{self=(this Map)}", map.toPayloadString())
        assertEquals(map.toString(), map.toPayloadString())

        val nested = mutableMapOf<String, Any>()
        nested["list"] = listOf(nested)
        assertEquals("{list=[(this Map)]}", nested.toPayloadString())

        val array = arrayOf<Any>("a", "b")
        array[1] = array
        assertEquals("[a, (this Collection)]", array.toPayloadString())
    }

    @Test
    fun `containers that appear more than once without a cycle are stringified each time`() {
        val shared = setOf(1)
        assertEquals("[{a=[1], b=[1]}]", listOf(mapOf("a" to shared, "b" to shared)).toPayloadString())
    }

    @Test
    fun `a map or set that defines its own format keeps it`() {
        val map = object : HashMap<String, Any>(mapOf("k" to "v")) {
            override fun toString(): String = "custom map"
        }
        val set = object : HashSet<Any>(setOf("v")) {
            override fun toString(): String = "custom set"
        }
        assertEquals("custom map", map.toPayloadString())
        assertEquals("custom set", set.toPayloadString())
        assertEquals("{m=custom map, a=[1]}", mapOf("m" to map, "a" to intArrayOf(1)).toPayloadString())
    }

    @Test
    fun `a list value that contains itself does not overflow the stack`() {
        val values = mutableListOf<AnyValue>(AnyValue.StringValue("a"))
        val listValue = AnyValue.ListValue(values)
        values.add(listValue)
        assertEquals("[a, (this Collection)]", listValue.toPayloadString())
    }
}
