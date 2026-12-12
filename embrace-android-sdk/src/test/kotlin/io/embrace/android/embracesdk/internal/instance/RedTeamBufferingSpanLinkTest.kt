package io.embrace.android.embracesdk.internal.instance

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.otel.spans.invalidEmbraceSpanContext
import io.embrace.android.embracesdk.internal.otel.spans.toEmbraceSpanContext
import io.opentelemetry.kotlin.tracing.createSpanContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Red-team reproduction of the link half of F43: before the SDK starts, a span action's addLink says true for a context that
 * can never be a link, as it would after start, and the link uses one of the span's slots.
 */
internal class RedTeamBufferingSpanLinkTest {

    private val instance = BufferingSdkInstance(FakeClock(currentTime = 1000L), FakeErrorHandler(throwOnSdkError = false))

    @Test
    fun `F43 addLink with an invalid context before start returns false`() {
        var result: Boolean? = null
        instance.recordCompletedSpan("span", 1, 2) {
            result = addLink(invalidEmbraceSpanContext)
        }
        assertFalse("addLink reported success for an invalid context", checkNotNull(result))
    }

    @Test
    fun `F43 invalid links before start do not use up the span's link slots`() {
        var lastLinkAdded: Boolean? = null
        instance.recordCompletedSpan("span", 1, 2) {
            repeat(OtelLimitsConfigImpl.getMaxCustomLinkCount()) { addLink(invalidEmbraceSpanContext) }
            lastLinkAdded = addLink(createSpanContext("0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331").toEmbraceSpanContext())
        }
        assertTrue("a valid link was refused after only invalid ones", checkNotNull(lastLinkAdded))
    }
}
