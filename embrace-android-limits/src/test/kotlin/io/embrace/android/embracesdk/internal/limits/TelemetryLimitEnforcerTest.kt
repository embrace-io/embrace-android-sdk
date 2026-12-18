package io.embrace.android.embracesdk.internal.limits

import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

internal class TelemetryLimitEnforcerTest {

    private val telemetryService = FakeInternalTelemetryService()

    private fun enforcer(exemptFromValueTruncation: (String) -> Boolean = { false }) =
        TelemetryLimitEnforcer(
            telemetryService = telemetryService,
            exemptFromValueTruncation = exemptFromValueTruncation,
        )

    @Test
    fun `name within the limit is untouched and nothing is reported`() {
        assertEquals("span", enforcer().truncateName("span", maxLength = 10))
        assertEquals(emptyList<Pair<String, AppliedLimitType>>(), telemetryService.appliedLimits)
    }

    @Test
    fun `name over the limit is truncated and reported`() {
        assertEquals("abcde...", enforcer().truncateName("abcdefghij", maxLength = 8))
        assertEquals(listOf("span_name" to AppliedLimitType.TruncateString), telemetryService.appliedLimits)
    }

    @Test
    fun `attributes within the limits are untouched and nothing is reported`() {
        val attributes = mapOf("key" to "value")
        assertEquals(
            attributes,
            enforcer().truncateAttributes(attributes, maxCount = 5, maxKeyLength = 10, maxValueLength = 10),
        )
        assertEquals(emptyList<Pair<String, AppliedLimitType>>(), telemetryService.appliedLimits)
    }

    @Test
    fun `attributes over the count limit drop the trailing entries and are reported`() {
        val attributes = mapOf("a" to "1", "b" to "2", "c" to "3")
        assertEquals(
            mapOf("a" to "1", "b" to "2"),
            enforcer().truncateAttributes(attributes, maxCount = 2, maxKeyLength = 10, maxValueLength = 10),
        )
        assertEquals(listOf("span_attribute" to AppliedLimitType.TruncateAttributes), telemetryService.appliedLimits)
    }

    @Test
    fun `over-long attribute keys and values are truncated and reported separately`() {
        assertEquals(
            mapOf("abcde..." to "vwxyz..."),
            enforcer().truncateAttributes(
                attributes = mapOf("abcdefghij" to "vwxyz12345"),
                maxCount = 5,
                maxKeyLength = 8,
                maxValueLength = 8,
            ),
        )
        assertEquals(
            listOf(
                "span_attribute_key" to AppliedLimitType.TruncateString,
                "span_attribute_value" to AppliedLimitType.TruncateString,
            ),
            telemetryService.appliedLimits,
        )
    }

    @Test
    fun `keys that collide after truncation keep the last value and are reported`() {
        assertEquals(
            mapOf("abcde..." to "2"),
            enforcer().truncateAttributes(
                attributes = mapOf("abcdefghi1" to "1", "abcdefghi2" to "2"),
                maxCount = 5,
                maxKeyLength = 8,
                maxValueLength = 8,
            ),
        )
        assertEquals(1, telemetryService.appliedLimits.count { it == "span_attribute_key" to AppliedLimitType.Drop })
    }

    @Test
    fun `non-string values keep their type unless their string form is over the limit`() {
        assertEquals(
            mapOf("long" to 1234567L, "list" to listOf("a", "b"), "longer" to "12345...", "longerList" to "[shor..."),
            enforcer().truncateAttributes(
                attributes = mapOf(
                    "long" to 1234567L,
                    "list" to listOf("a", "b"),
                    "longer" to 1234567890123L,
                    "longerList" to listOf("short", "vwxyz12345"),
                ),
                maxCount = 5,
                maxKeyLength = 10,
                maxValueLength = 8,
            ),
        )
        assertEquals(2, telemetryService.appliedLimits.count { it.first == "span_attribute_value" })
    }

    @Test
    fun `stack trace keys skip the value limit and are cut by line at 32768 characters, whatever their type`() {
        val enforcer = enforcer(exemptFromValueTruncation = { it == "stacktrace" })
        assertEquals(
            "stacktrace" to "vwxyz12345",
            enforcer.truncateAttribute("stacktrace", "vwxyz12345", maxKeyLength = 10, maxValueLength = 8),
        )
        assertEquals(
            "other" to "vwxyz...",
            enforcer.truncateAttribute("other", "vwxyz12345", maxKeyLength = 10, maxValueLength = 8),
        )
        val shortList = listOf("frame")
        assertSame(shortList, enforcer.truncateAttribute("stacktrace", shortList, maxKeyLength = 10, maxValueLength = 1).second)
        assertEquals(listOf("span_attribute_value" to AppliedLimitType.TruncateString), telemetryService.appliedLimits)

        telemetryService.appliedLimits.clear()
        val text = (0 until 5000).joinToString("\n") { "at frame$it" }
        assertEquals(
            text.substring(0, text.lastIndexOf('\n', 32768)),
            enforcer.truncateAttribute("stacktrace", text, maxKeyLength = 10, maxValueLength = 8).second,
        )
        val frames = (0 until 5000).map { "at frame$it\n" }
        val framesText = frames.toString()
        assertEquals(
            framesText.substring(0, framesText.lastIndexOf('\n', 32768)),
            enforcer.truncateAttribute("stacktrace", frames, maxKeyLength = 10, maxValueLength = 8).second,
        )
        assertEquals(List(2) { "span_attribute_value" to AppliedLimitType.TruncateString }, telemetryService.appliedLimits)
    }

    @Test
    fun `capCount leaves a list within the limit alone`() {
        val items = listOf(1, 2, 3)
        assertEquals(items, enforcer().capCount(items, max = 3, telemetryType = "span_event"))
        assertEquals(emptyList<Pair<String, AppliedLimitType>>(), telemetryService.appliedLimits)
    }

    @Test
    fun `capCount drops the excess and reports it against the given telemetry type`() {
        assertEquals(listOf(1, 2), enforcer().capCount(listOf(1, 2, 3, 4), max = 2, telemetryType = "span_link"))
        assertEquals(listOf("span_link" to AppliedLimitType.Drop), telemetryService.appliedLimits)
    }

    @Test
    fun `otelLimits defaults to the instrumented config`() {
        assertSame(OtelLimitsConfigImpl, enforcer().otelLimits)
    }
}
