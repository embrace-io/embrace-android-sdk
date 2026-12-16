package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.spans.invalidEmbraceSpanContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChildSpanDataCollectorTest {

    private val clock = FakeClock(currentTime = 1_700_000_000_000L)
    private val collector = ChildSpanDataCollector(clock, "exception")

    @Test
    fun `links are rejected`() {
        assertFalse(collector.addLink(invalidEmbraceSpanContext))
        assertTrue(collector.attributes.isEmpty())
        assertTrue(collector.events.isEmpty())
    }

    @Test
    fun `collected values do not change when the caller mutates them afterwards`() {
        val bytes = byteArrayOf(1, 2, 3)
        val list = mutableListOf("a")
        val eventAttributes = mutableMapOf("list" to list, "bytes" to bytes)
        assertTrue(collector.setAttribute("bytes", bytes))
        assertTrue(collector.setAttribute("list", list))
        assertTrue(collector.addEvent("event", attributes = eventAttributes))

        bytes[0] = 9
        list.add("b")
        eventAttributes["late"] = "value"

        assertArrayEquals(byteArrayOf(1, 2, 3), collector.attributes["bytes"] as ByteArray)
        assertEquals(listOf("a"), collector.attributes["list"])
        val event = collector.events.single()
        assertEquals(setOf("list", "bytes"), event.attributes.keys)
        assertEquals(listOf("a"), event.attributes["list"])
        assertArrayEquals(byteArrayOf(1, 2, 3), event.attributes["bytes"] as ByteArray)
    }

    @Test
    fun `recordException adds an exception event at the current time`() {
        assertTrue(collector.recordException(IllegalStateException("boom"), mapOf("key" to "value")))
        val event = collector.events.single()
        assertEquals("exception", event.name)
        assertEquals(clock.now().millisToNanos(), event.timestampNanos)
        assertEquals("java.lang.IllegalStateException", event.attributes["exception.type"])
        assertEquals("boom", event.attributes["exception.message"])
        assertEquals("value", event.attributes["key"])
        assertEquals(
            listOf("exception.type", "exception.message", "exception.stacktrace", "key"),
            event.attributes.keys.toList(),
        )
    }
}
