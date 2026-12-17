@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.instance

import io.embrace.android.embracesdk.api.SdkApi
import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.api.delegate.ChildSpanDataCollector
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.spans.toEmbraceSpanContext
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.spans.SpanDsl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Red-team tests (run android-9.5.0-to-ccff0cb-r3, area: public API and OTel layer).
 * Each test states the expected behavior and fails at ccff0cb51.
 */
internal class RedTeamR3BufferingTest {

    private lateinit var clock: FakeClock
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var instance: BufferingSdkInstance
    private lateinit var sdk: SdkApiDispatcher
    private lateinit var target: RecordingTarget

    @Before
    fun setUp() {
        clock = FakeClock(currentTime = 1000L)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        instance = BufferingSdkInstance(clock, errorHandler)
        target = RecordingTarget()
        sdk = SdkApiDispatcher(
            instance,
            FakeInternalTelemetryService(),
            errorHandler,
            ExternalOtelConfig(),
            onStart = { _, _ -> },
            onDisable = {},
        )
    }

    /**
     * After the SDK starts, EmbraceSpanImpl.setAttribute guards the conversion of a value, so an attribute whose toString()
     * throws returns false and the rest of the action still applies. Before start the same action must not lose what follows.
     */
    @Test
    fun `pre-start span action keeps what follows an attribute whose toString throws`() {
        val results = mutableListOf<Boolean>()
        val recorded = sdk.recordCompletedSpan("span", 1, 2, null, null) {
            results += setAttribute("before", "x")
            results += setAttribute("hostile", Hostile())
            results += setAttribute("after", "y")
            results += addEvent("after-event")
        }
        assertTrue(recorded)
        instance.drainCompletedSpans(target)

        val span = target.spans.single()
        assertEquals("x", span.attributes["before"])
        assertEquals("the action stopped at the hostile attribute: results=$results", "y", span.attributes["after"])
        assertEquals(listOf("after-event"), span.events)
    }

    /**
     * The startup and UI-load child span actions run against ChildSpanDataCollector under the same dispatcher guard.
     */
    @Test
    fun `child span collector does not throw for an attribute whose toString throws`() {
        val collector = ChildSpanDataCollector(clock, "exception")
        collector.setAttribute("before", "x")
        collector.setAttribute("hostile", Hostile())
        collector.setAttribute("after", "y")
        assertEquals("y", collector.attributes["after"])
    }

    /**
     * A no-op span can never be linked. Before start it must not take one of the span's link slots from a link that can.
     */
    @Test
    fun `pre-start links to a no-op span do not use up the link slots`() {
        val noop = sdk.startSpan("not-started-yet")
        val remote = io.opentelemetry.kotlin.tracing.SpanContext.create(
            "0af7651916cd43dd8448eb211c80319c",
            "b7ad6b7169203331",
        ) {
            isSampled = true
            isRemote = true
        }.toEmbraceSpanContext()
        var validLinkAccepted = false
        sdk.recordCompletedSpan("span", 1, 2, null, null) {
            repeat(OtelLimitsConfigImpl.getMaxCustomLinkCount()) { addLink(noop) }
            validLinkAccepted = addLink(remote, mapOf("key" to "value"))
        }
        instance.drainCompletedSpans(target)

        assertTrue("the valid link was refused", validLinkAccepted)
        assertTrue(target.spans.single().links.any { it.spanId == "b7ad6b7169203331" })
    }

    private class Hostile {
        override fun toString(): String = error("hostile toString")
    }

    private class CapturingSpanDsl : SpanDsl {
        val attributes = mutableMapOf<String, Any>()
        val events = mutableListOf<String>()
        val links = mutableListOf<SpanContext>()

        override fun setAttribute(key: String, value: Any): Boolean {
            attributes[key] = value
            return true
        }

        override fun addLink(linkedSpanContext: SpanContext, attributes: Map<String, Any>): Boolean =
            links.add(linkedSpanContext)

        override fun addEvent(name: String, timestampMs: Long?, attributes: Map<String, Any>): Boolean = events.add(name)

        override fun recordException(exception: Throwable, attributes: Map<String, Any>): Boolean = events.add("exception")
    }

    private class RecordingTarget : SdkApi by NoopSdkInstance(FakeClock(), FakeErrorHandler(), "") {
        val spans = mutableListOf<CapturingSpanDsl>()

        override fun recordCompletedSpan(
            name: String,
            startTimeMs: Long,
            endTimeMs: Long,
            errorCode: ErrorCode?,
            parent: SpanContext?,
            action: (SpanDsl.() -> Unit)?,
        ): Boolean {
            spans.add(CapturingSpanDsl().apply { action?.invoke(this) })
            return true
        }
    }
}
