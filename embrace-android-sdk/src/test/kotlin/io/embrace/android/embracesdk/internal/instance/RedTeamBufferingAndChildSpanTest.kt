@file:OptIn(InternalApi::class)

package io.embrace.android.embracesdk.internal.instance

import io.embrace.android.embracesdk.annotation.InternalApi
import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.api.delegate.ChildSpanDataCollector
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.spans.SpanDsl
import io.embrace.android.embracesdk.spans.SpanStartDsl
import io.embrace.android.embracesdk.spans.TracingApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class RedTeamBufferingAndChildSpanTest {

    private val hostileToString = object {
        override fun toString(): String = error("hostile toString")
    }

    @Test
    fun `buffered NoopEmbraceSdkSpan links are rejected without consuming custom link slots`() {
        val clock = FakeClock(currentTime = 1000L)
        val instance = BufferingSdkInstance(clock, FakeErrorHandler(throwOnSdkError = false))
        val validContext = FakeEmbraceSdkSpan.stopped().spanContext
        val linkResults = mutableListOf<Boolean>()

        instance.recordCompletedSpan("span", 1, 2) {
            repeat(OtelLimitsConfigImpl.getMaxCustomLinkCount()) {
                linkResults.add(addLink(NoopEmbraceSdkSpan))
            }
            linkResults.add(addLink(validContext))
        }

        val recordedLinks = mutableListOf<SpanContext>()
        val target = RecordingTracingApi(onLink = { recordedLinks.add(it) })
        instance.drainCompletedSpans(target)

        assertTrue(linkResults.dropLast(1).all { !it })
        assertTrue(linkResults.last())
        assertEquals(listOf(validContext), recordedLinks)
    }

    @Test
    fun `buffered setAttribute with throwing toString returns false without aborting later DSL calls`() {
        val clock = FakeClock(currentTime = 1000L)
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val buffer = BufferingSdkInstance(clock, errorHandler)
        val dispatcher = SdkApiDispatcher(
            initialTarget = buffer,
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = errorHandler,
            otelConfig = ExternalOtelConfig(),
            onStart = { _, _ -> },
            onDisable = {},
        )

        var badResult: Boolean? = null
        var afterBadRan = false
        dispatcher.recordCompletedSpan("span", 1, 2) {
            setAttribute("before", "ok")
            badResult = setAttribute("bad", hostileToString)
            setAttribute("after", "ok")
            afterBadRan = true
        }

        val recordedAttrs = mutableMapOf<String, Any>()
        buffer.drainCompletedSpans(RecordingTracingApi(onAttr = { k, v -> recordedAttrs[k] = v }))

        assertEquals(false, badResult)
        assertTrue(afterBadRan)
        assertEquals(mapOf("before" to "ok", "after" to "ok"), recordedAttrs)
    }

    @Test
    fun `ChildSpanDataCollector setAttribute with throwing toString returns false without aborting later DSL calls`() {
        val collector = ChildSpanDataCollector(FakeClock(currentTime = 1000L), "exception")

        assertTrue(collector.setAttribute("before", "ok"))
        assertFalse(collector.setAttribute("bad", hostileToString))
        assertTrue(collector.setAttribute("after", "ok"))
        assertEquals(mapOf("before" to "ok", "after" to "ok"), collector.attributes)
    }

    private class RecordingTracingApi(
        private val onAttr: (String, Any) -> Unit = { _, _ -> },
        private val onLink: (SpanContext) -> Unit = {},
    ) : TracingApi {
        @Deprecated("Deprecated")
        override fun createSpan(
            name: String,
            parent: SpanContext?,
            autoTerminationMode: AutoTerminationMode,
        ): EmbraceSpan = NoopEmbraceSdkSpan

        override fun startSpan(
            name: String,
            parent: SpanContext?,
            startTimeMs: Long?,
            autoTerminationMode: AutoTerminationMode,
            configure: (SpanStartDsl.() -> Unit)?,
        ): EmbraceSpan = NoopEmbraceSdkSpan

        override fun <T> recordSpan(
            name: String,
            parent: SpanContext?,
            autoTerminationMode: AutoTerminationMode,
            configure: (SpanStartDsl.() -> Unit)?,
            code: (EmbraceSpan) -> T,
        ): T = code(NoopEmbraceSdkSpan)

        override fun recordCompletedSpan(
            name: String,
            startTimeMs: Long,
            endTimeMs: Long,
            errorCode: ErrorCode?,
            parent: SpanContext?,
            action: (SpanDsl.() -> Unit)?,
        ): Boolean {
            action?.invoke(
                object : SpanDsl {
                    override fun setAttribute(key: String, value: Any): Boolean {
                        onAttr(key, value)
                        return true
                    }

                    override fun addLink(linkedSpanContext: SpanContext, attributes: Map<String, Any>): Boolean {
                        onLink(linkedSpanContext)
                        return true
                    }

                    override fun addEvent(name: String, timestampMs: Long?, attributes: Map<String, Any>): Boolean = true

                    override fun recordException(exception: Throwable, attributes: Map<String, Any>): Boolean = true
                },
            )
            return true
        }

        @Deprecated("Deprecated")
        override fun getSpan(spanId: String): EmbraceSpan? = null
    }
}
