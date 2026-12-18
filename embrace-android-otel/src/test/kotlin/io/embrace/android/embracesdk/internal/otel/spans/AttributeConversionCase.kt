package io.embrace.android.embracesdk.internal.otel.spans

import io.opentelemetry.kotlin.attributes.AnyValue
import java.math.BigDecimal
import java.math.BigInteger

/**
 * An attribute value, the string it has in the Embrace payload, and the value an OTel exporter receives.
 */
internal class AttributeConversionCase(
    val name: String,
    val value: Any,
    val embrace: String?,
    val otlp: Any,
)

internal val attributeConversionCases: List<AttributeConversionCase> = listOf(
    AttributeConversionCase(
        name = "string",
        value = "value",
        embrace = "value",
        otlp = "value",
    ),
    AttributeConversionCase(
        name = "boolean",
        value = true,
        embrace = "true",
        otlp = true,
    ),
    AttributeConversionCase(
        name = "int",
        value = 42,
        embrace = "42",
        otlp = 42L,
    ),
    AttributeConversionCase(
        name = "long",
        value = 42L,
        embrace = "42",
        otlp = 42L,
    ),
    AttributeConversionCase(
        name = "short",
        value = 42.toShort(),
        embrace = "42",
        otlp = 42L,
    ),
    AttributeConversionCase(
        name = "byte",
        value = 42.toByte(),
        embrace = "42",
        otlp = 42L,
    ),
    AttributeConversionCase(
        name = "char",
        value = 'c',
        embrace = "c",
        otlp = "c",
    ),
    AttributeConversionCase(
        name = "double",
        value = 1.5,
        embrace = "1.5",
        otlp = 1.5,
    ),
    AttributeConversionCase(
        name = "whole double",
        value = 42.0,
        embrace = "42.0",
        otlp = 42.0,
    ),
    AttributeConversionCase(
        name = "zero double",
        value = 0.0,
        embrace = "0.0",
        otlp = 0.0,
    ),
    AttributeConversionCase(
        name = "negative zero double",
        value = -0.0,
        embrace = "-0.0",
        otlp = -0.0,
    ),
    AttributeConversionCase(
        name = "large double",
        value = 1.0E10,
        embrace = "1.0E10",
        otlp = 1.0E10,
    ),
    AttributeConversionCase(
        name = "NaN double",
        value = Double.NaN,
        embrace = "NaN",
        otlp = Double.NaN,
    ),
    AttributeConversionCase(
        name = "float",
        value = 1.1f,
        embrace = "1.1",
        otlp = 1.1,
    ),
    AttributeConversionCase(
        name = "whole float",
        value = 42.0f,
        embrace = "42.0",
        otlp = 42.0,
    ),
    AttributeConversionCase(
        name = "big decimal",
        value = BigDecimal("42.00"),
        embrace = "42.00",
        otlp = "42.00",
    ),
    AttributeConversionCase(
        name = "big integer",
        value = BigInteger.ONE.shiftLeft(70),
        embrace = "1180591620717411303424",
        otlp = "1180591620717411303424",
    ),
    AttributeConversionCase(
        name = "object",
        value = StringBuilder("built"),
        embrace = "built",
        otlp = "built",
    ),
    AttributeConversionCase(
        name = "string list",
        value = listOf("a", "b"),
        embrace = "[a, b]",
        otlp = listOf("a", "b"),
    ),
    AttributeConversionCase(
        name = "boolean list",
        value = listOf(true, false),
        embrace = "[true, false]",
        otlp = listOf(true, false),
    ),
    AttributeConversionCase(
        name = "int list",
        value = listOf(1, 2),
        embrace = "[1, 2]",
        otlp = listOf(1L, 2L),
    ),
    AttributeConversionCase(
        name = "long list",
        value = listOf(1L, 2L),
        embrace = "[1, 2]",
        otlp = listOf(1L, 2L),
    ),
    AttributeConversionCase(
        name = "int and long list",
        value = listOf(1, 2L),
        embrace = "[1, 2]",
        otlp = listOf(1L, 2L),
    ),
    AttributeConversionCase(
        name = "short list",
        value = listOf(1.toShort(), 2.toShort()),
        embrace = "[1, 2]",
        otlp = listOf(1L, 2L),
    ),
    AttributeConversionCase(
        name = "byte list",
        value = listOf(1.toByte(), 2.toByte()),
        embrace = "[1, 2]",
        otlp = listOf(1L, 2L),
    ),
    AttributeConversionCase(
        name = "char list",
        value = listOf('a', 'b'),
        embrace = "[a, b]",
        otlp = "[a, b]",
    ),
    AttributeConversionCase(
        name = "double list",
        value = listOf(1.0, 2.5),
        embrace = "[1.0, 2.5]",
        otlp = listOf(1.0, 2.5),
    ),
    AttributeConversionCase(
        name = "whole double list",
        value = listOf(1.0, 2.0),
        embrace = "[1.0, 2.0]",
        otlp = listOf(1.0, 2.0),
    ),
    AttributeConversionCase(
        name = "float list",
        value = listOf(1.1f, 2.0f),
        embrace = "[1.1, 2.0]",
        otlp = listOf(1.1, 2.0),
    ),
    AttributeConversionCase(
        name = "float and double list",
        value = listOf(1.1f, 2.0),
        embrace = "[1.1, 2.0]",
        otlp = listOf(1.1, 2.0),
    ),
    AttributeConversionCase(
        name = "big decimal list",
        value = listOf(BigDecimal("42.00")),
        embrace = "[42.00]",
        otlp = "[42.00]",
    ),
    AttributeConversionCase(
        name = "byte array list",
        value = listOf(byteArrayOf(1, 2), byteArrayOf(3)),
        embrace = "[[1, 2], [3]]",
        otlp = AnyValue.ListValue(listOf(AnyValue.BytesValue(byteArrayOf(1, 2)), AnyValue.BytesValue(byteArrayOf(3)))),
    ),
    AttributeConversionCase(
        name = "any value list",
        value = listOf(AnyValue.LongValue(1), AnyValue.StringValue("a")),
        embrace = "[1, a]",
        otlp = AnyValue.ListValue(listOf(AnyValue.LongValue(1), AnyValue.StringValue("a"))),
    ),
    AttributeConversionCase(
        name = "empty list",
        value = emptyList<Any>(),
        embrace = "[]",
        otlp = emptyList<Any>(),
    ),
    AttributeConversionCase(
        name = "mixed list",
        value = listOf("a", 1, null),
        embrace = "[a, 1, null]",
        otlp = "[a, 1, null]",
    ),
    AttributeConversionCase(
        name = "mixed number list",
        value = listOf(1, 2.5),
        embrace = "[1, 2.5]",
        otlp = "[1, 2.5]",
    ),
    AttributeConversionCase(
        name = "nested list",
        value = nestedList(20),
        embrace = "[".repeat(20) + "a" + "]".repeat(20),
        otlp = "[".repeat(20) + "a" + "]".repeat(20),
    ),
    AttributeConversionCase(
        name = "set",
        value = setOf("a", "b"),
        embrace = "[a, b]",
        otlp = "[a, b]",
    ),
    AttributeConversionCase(
        name = "map",
        value = mapOf("k" to "v", "n" to 1.0),
        embrace = "{k=v, n=1.0}",
        otlp = "{k=v, n=1.0}",
    ),
    AttributeConversionCase(
        name = "map with keys that print the same",
        value = mapOf(1 to "a", "1" to "b"),
        embrace = "{1=a, 1=b}",
        otlp = "{1=a, 1=b}",
    ),
    AttributeConversionCase(
        name = "byte array",
        value = byteArrayOf(1, 2),
        embrace = "[1, 2]",
        otlp = AnyValue.BytesValue(byteArrayOf(1, 2)),
    ),
    AttributeConversionCase(
        name = "null any value",
        value = AnyValue.NullValue,
        embrace = null,
        otlp = AnyValue.NullValue,
    ),
    AttributeConversionCase(
        name = "string any value",
        value = AnyValue.StringValue("value"),
        embrace = "value",
        otlp = "value",
    ),
    AttributeConversionCase(
        name = "bool any value",
        value = AnyValue.BoolValue(true),
        embrace = "true",
        otlp = true,
    ),
    AttributeConversionCase(
        name = "long any value",
        value = AnyValue.LongValue(42),
        embrace = "42",
        otlp = 42L,
    ),
    AttributeConversionCase(
        name = "double any value",
        value = AnyValue.DoubleValue(42.0),
        embrace = "42.0",
        otlp = 42.0,
    ),
    AttributeConversionCase(
        name = "bytes any value",
        value = AnyValue.BytesValue(byteArrayOf(1, 2)),
        embrace = "[1, 2]",
        otlp = AnyValue.BytesValue(byteArrayOf(1, 2)),
    ),
    AttributeConversionCase(
        name = "list any value",
        value = AnyValue.ListValue(listOf(AnyValue.StringValue("a"), AnyValue.DoubleValue(1.0), AnyValue.NullValue)),
        embrace = "[a, 1.0, null]",
        otlp = AnyValue.ListValue(listOf(AnyValue.StringValue("a"), AnyValue.DoubleValue(1.0), AnyValue.NullValue)),
    ),
    AttributeConversionCase(
        name = "map any value",
        value = AnyValue.MapValue(mapOf("k" to AnyValue.ListValue(listOf(AnyValue.LongValue(1))))),
        embrace = "{k=[1]}",
        otlp = AnyValue.MapValue(mapOf("k" to AnyValue.ListValue(listOf(AnyValue.LongValue(1))))),
    ),
    AttributeConversionCase(
        name = "string array",
        value = arrayOf("a", "b"),
        embrace = "[a, b]",
        otlp = listOf("a", "b"),
    ),
    AttributeConversionCase(
        name = "boolean array",
        value = booleanArrayOf(true, false),
        embrace = "[true, false]",
        otlp = listOf(true, false),
    ),
    AttributeConversionCase(
        name = "int array",
        value = intArrayOf(1, 2),
        embrace = "[1, 2]",
        otlp = listOf(1L, 2L),
    ),
    AttributeConversionCase(
        name = "long array",
        value = longArrayOf(1, 2),
        embrace = "[1, 2]",
        otlp = listOf(1L, 2L),
    ),
    AttributeConversionCase(
        name = "double array",
        value = doubleArrayOf(1.0, 2.5),
        embrace = "[1.0, 2.5]",
        otlp = listOf(1.0, 2.5),
    ),
    AttributeConversionCase(
        name = "float array",
        value = floatArrayOf(1.1f, 2.0f),
        embrace = "[1.1, 2.0]",
        otlp = listOf(1.1, 2.0),
    ),
    AttributeConversionCase(
        name = "short array",
        value = shortArrayOf(1, 2),
        embrace = "[1, 2]",
        otlp = listOf(1L, 2L),
    ),
    AttributeConversionCase(
        name = "char array",
        value = charArrayOf('a', 'b'),
        embrace = "[a, b]",
        otlp = "[a, b]",
    ),
    AttributeConversionCase(
        name = "empty array",
        value = emptyArray<String>(),
        embrace = "[]",
        otlp = emptyList<Any>(),
    ),
    AttributeConversionCase(
        name = "mixed array",
        value = arrayOf<Any?>("a", 1, null),
        embrace = "[a, 1, null]",
        otlp = "[a, 1, null]",
    ),
    AttributeConversionCase(
        name = "map of arrays and any values",
        value = mapOf("k" to AnyValue.StringValue("v"), "n" to arrayOf(1, 2)),
        embrace = "{k=v, n=[1, 2]}",
        otlp = "{k=v, n=[1, 2]}",
    ),
    AttributeConversionCase(
        name = "list that contains itself through a map",
        value = mutableListOf<Any>("a").apply { add(mapOf("m" to this)) },
        embrace = "[a, {m=(this Collection)}]",
        otlp = "[a, {m=(this Collection)}]",
    ),
    AttributeConversionCase(
        name = "list any value that contains itself",
        value = AnyValue.ListValue(mutableListOf<AnyValue>(AnyValue.StringValue("a")).apply { add(AnyValue.ListValue(this)) }),
        embrace = "[a, null]",
        otlp = AnyValue.ListValue(listOf(AnyValue.StringValue("a"), AnyValue.NullValue)),
    ),
    AttributeConversionCase(
        name = "map any value that contains itself",
        value = AnyValue.MapValue(mutableMapOf<String, AnyValue>().apply { put("k", AnyValue.MapValue(this)) }),
        embrace = "{k=null}",
        otlp = AnyValue.MapValue(mapOf("k" to AnyValue.NullValue)),
    ),
)

private fun nestedList(depth: Int): Any = (1..depth).fold<Int, Any>("a") { inner, _ -> listOf(inner) }
