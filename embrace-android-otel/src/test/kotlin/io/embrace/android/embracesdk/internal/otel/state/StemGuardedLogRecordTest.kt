package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StemGuardedLogRecordTest {

    private val real = FakeReadWriteLogRecord()
    private val guarded = StemGuardedLogRecord(real)

    private val writes: List<ReadWriteLogRecord.(String) -> Unit> = listOf(
        { setBooleanAttribute(it, true) },
        { setStringAttribute(it, "text") },
        { setLongAttribute(it, 1L) },
        { setDoubleAttribute(it, 1.0) },
        { setBooleanListAttribute(it, listOf(true)) },
        { setStringListAttribute(it, listOf("text")) },
        { setLongListAttribute(it, listOf(1L)) },
        { setDoubleListAttribute(it, listOf(1.0)) },
        { setByteArrayAttribute(it, byteArrayOf(1)) },
        { setAnyValueAttribute(it, AnyValue.StringValue("any")) },
    )

    @Test
    fun `every way of writing a stem attribute is dropped`() {
        writes.forEachIndexed { index, write -> guarded.write(StateAttributes.STEM + "key$index") }

        assertTrue(real.attributes.isEmpty())
    }

    @Test
    fun `every way of writing any other attribute reaches the wrapped record`() {
        writes.forEachIndexed { index, write -> guarded.write("key$index") }

        assertEquals(writes.indices.map { "key$it" }, real.attributes.keys.toList())
    }

    @Test
    fun `a stem attribute cannot be removed and any other can`() {
        real.setLongAttribute(StateAttributes.SEQUENCE, 3L)
        real.setStringAttribute("own", "attribute")

        guarded.removeAttribute(StateAttributes.SEQUENCE)
        guarded.removeAttribute("own")

        assertEquals(mapOf<String, Any>(StateAttributes.SEQUENCE to 3L), real.attributes)
    }

    @Test
    fun `v1's stem can still be written`() {
        guarded.setStringAttribute(StateAttributes.LEGACY_STEM + "network", "wifi")

        assertEquals("wifi", real.attributes[StateAttributes.LEGACY_STEM + "network"])
    }

    @Test
    fun `everything else is the real record's`() {
        guarded.body = "changed"
        guarded.timestamp = 5L

        assertEquals("changed", real.body)
        assertEquals(5L, real.timestamp)
        assertSame(real.attributes, guarded.attributes)
    }
}
