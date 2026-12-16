package io.embrace.android.embracesdk.internal.otel.sdk

import io.opentelemetry.kotlin.attributes.AnyValue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicInteger

internal class AttributeValueExtTest {

    @Test
    fun `immutable scalars are kept as they are`() {
        listOf<Any>("value", true, 1, 2L, 3.toShort(), 4.toByte(), 1.5f, 2.5, BigDecimal("42.00"), BigInteger.TEN).forEach {
            assertSame(it, it.toAttributeValue())
        }
    }

    @Test
    fun `byte arrays are copied`() {
        val bytes = byteArrayOf(1, 2)
        val retained = bytes.toAttributeValue() as ByteArray
        bytes[0] = 9
        assertNotSame(bytes, retained)
        assertArrayEquals(byteArrayOf(1, 2), retained)
    }

    @Test
    fun `homogeneous lists are copied`() {
        listOf<MutableList<Any>>(
            mutableListOf("a", "b"),
            mutableListOf(true),
            mutableListOf(1, 2L, 3.toShort(), 4.toByte()),
            mutableListOf(1.5f, 2.5),
            mutableListOf(),
        ).forEach { list ->
            val expected = list.toList()
            val retained = list.toAttributeValue()
            list.add("mutated")
            assertEquals(expected, retained)
        }
    }

    @Test
    fun `arrays are copied to a list`() {
        val array = arrayOf("a", "b")
        val retained = array.toAttributeValue()
        array[0] = "mutated"
        assertEquals(listOf("a", "b"), retained)
    }

    @Test
    fun `lists of byte arrays copy each array`() {
        val bytes = byteArrayOf(1)
        val retained = mutableListOf(bytes).toAttributeValue() as List<*>
        bytes[0] = 9
        assertArrayEquals(byteArrayOf(1), retained.single() as ByteArray)
    }

    @Test
    fun `mixed lists are stringified`() {
        assertEquals("[a, 1]", listOf("a", 1).toAttributeValue())
    }

    @Test
    fun `other objects are stringified`() {
        val obj = object {
            override fun toString(): String = "custom"
        }
        assertEquals("custom", obj.toAttributeValue())
    }

    @Test
    fun `mutable numbers are stringified`() {
        assertEquals("1", AtomicInteger(1).toAttributeValue())
    }

    @Test
    fun `any values are copied deeply`() {
        val bytes = byteArrayOf(1)
        val list = mutableListOf<AnyValue>(AnyValue.BytesValue(bytes))
        val retained = AnyValue.MapValue(mapOf("list" to AnyValue.ListValue(list))).toAttributeValue()
        bytes[0] = 9
        list.add(AnyValue.StringValue("mutated"))

        val retainedList = ((retained as AnyValue.MapValue).value.getValue("list") as AnyValue.ListValue).value
        assertArrayEquals(byteArrayOf(1), (retainedList.single() as AnyValue.BytesValue).value)
    }

    @Test
    fun `null keys and values are dropped from maps`() {
        @Suppress("UNCHECKED_CAST")
        val attributes = mapOf<String?, Any?>("key" to "value", "null-value" to null, null to "null-key") as Map<String, Any>
        assertEquals(mapOf("key" to "value"), attributes.toAttributeValues())
    }
}
