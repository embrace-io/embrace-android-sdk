package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.spans.invalidEmbraceSpanContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Red-team tests for the collector behind addStartupTraceChildSpan and addLoadTraceChildSpan (C8, cases 3.S4, 3.S6, 3.S17
 * and 3.S18). No SDK test references ChildSpanDataCollector.
 * Belongs at embrace-android-sdk/src/test/kotlin/io/embrace/android/embracesdk/internal/api/delegate/.
 */
internal class RedTeamChildSpanDataCollectorTest {

    private val clock = FakeClock(currentTime = 1_700_000_000_000L)
    private val collector = ChildSpanDataCollector(clock, "exception")

    // 3.S17
    @Test
    fun `C8 3_S17 links are rejected`() {
        assertFalse(collector.addLink(invalidEmbraceSpanContext))
        assertTrue(collector.attributes.isEmpty())
        assertTrue(collector.events.isEmpty())
    }

    // 3.S4: #5227 copies values when they are set
    @Test
    fun `C8 3_S4 collected values do not change when the caller mutates them afterwards`() {
        val bytes = byteArrayOf(1, 2, 3)
        val list = mutableListOf("a")
        val eventAttributes = mutableMapOf<String, Any>("list" to list, "bytes" to bytes)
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

    // 3.S18
    @Test
    fun `C8 3_S18 recordException adds an exception event at the current time`() {
        assertTrue(collector.recordException(IllegalStateException("boom"), mapOf("key" to "value")))
        val event = collector.events.single()
        assertEquals("exception", event.name)
        assertEquals(clock.now().millisToNanos(), event.timestampNanos)
        assertEquals("java.lang.IllegalStateException", event.attributes["exception.type"])
        assertEquals("boom", event.attributes["exception.message"])
        assertEquals("value", event.attributes["key"])
    }

    // 3.S6: EmbraceSpan.addEvent accepts a nanosecond timestamp and converts it; the same DSL on a child span should too
    @Test
    fun `C8 3_S6 nanosecond event timestamp is normalized like on a span`() {
        val nowNanos = clock.now().millisToNanos()
        assertTrue(collector.addEvent("event", timestampMs = nowNanos))
        assertEquals(nowNanos, collector.events.single().timestampNanos)
    }
}
