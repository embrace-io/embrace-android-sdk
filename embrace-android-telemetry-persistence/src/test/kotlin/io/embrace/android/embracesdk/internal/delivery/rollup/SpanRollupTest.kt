package io.embrace.android.embracesdk.internal.delivery.rollup

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

internal class SpanRollupTest {

    private lateinit var errorHandler: FakeErrorHandler

    private val a1 = Span(spanId = "a1", name = "a")
    private val a2 = Span(spanId = "a2", name = "a")
    private val a3 = Span(spanId = "a3", name = "a")
    private val b1 = Span(spanId = "b1", name = "b")
    private val b2 = Span(spanId = "b2", name = "b")

    @Before
    fun setUp() {
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
    }

    @Test
    fun `rule changes and removes only the spans it applies to`() {
        val changed = a3.copy(traceId = "changed")
        val rule = FakeSpanRollupRule("a") { listOf(it[0], null, changed) }

        assertEquals(listOf(b1, a1, b2, changed), createRollup(rule).rollup(listOf(b1, a1, a2, b2, a3)))
        assertEquals(listOf(listOf(a1, a2, a3)), rule.received)
    }

    @Test
    fun `payload spans and snapshots are rolled up together and stay in their collections`() {
        val changed = a3.copy(traceId = "changed")
        val rule = FakeSpanRollupRule("a") { listOf(null, it[1], changed) }
        val payload = SessionPartPayload(
            spans = listOf(a1, b1, a2),
            spanSnapshots = listOf(b2, a3),
            sharedLibSymbolMapping = mapOf("lib" to "symbols"),
        )

        val expected = payload.copy(spans = listOf(b1, a2), spanSnapshots = listOf(b2, changed))
        assertEquals(expected, createRollup(rule).rollup(payload))
        assertEquals(listOf(listOf(a1, a2, a3)), rule.received)
    }

    @Test
    fun `absent collection stays absent when the other changes`() {
        val rollup = createRollup(FakeSpanRollupRule("a") { listOf(null) })

        val completedOnly = rollup.rollup(SessionPartPayload(spans = listOf(a1)))
        assertEquals(emptyList<Span>(), completedOnly.spans)
        assertNull(completedOnly.spanSnapshots)

        val snapshotsOnly = rollup.rollup(SessionPartPayload(spanSnapshots = listOf(a1)))
        assertNull(snapshotsOnly.spans)
        assertEquals(emptyList<Span>(), snapshotsOnly.spanSnapshots)
    }

    @Test
    fun `same instance returned when nothing changed`() {
        val unchanged = FakeSpanRollupRule("a") { it.toList() }
        val unmatched = FakeSpanRollupRule("c") { emptyList() }
        val rollup = createRollup(unchanged, unmatched)
        val spans = listOf(a1, b1)
        val payload = SessionPartPayload(spans = spans, spanSnapshots = listOf(a2))

        assertSame(spans, rollup.rollup(spans))
        assertSame(payload, rollup.rollup(payload))
        assertEquals(0, unmatched.received.size)
    }

    @Test
    fun `later rule receives the output of an earlier one`() {
        val changed = a2.copy(traceId = "changed")
        val first = FakeSpanRollupRule("a") { listOf(null, changed) }
        val second = FakeSpanRollupRule("a") { it }

        assertEquals(listOf(changed), createRollup(first, second).rollup(listOf(a1, a2)))
        assertEquals(listOf(listOf(changed)), second.received)
    }

    @Test
    fun `failing rule is reported and leaves its spans unchanged`() {
        val throwing = FakeSpanRollupRule("a") { error("failed") }
        val wrongSize = FakeSpanRollupRule("a") { emptyList() }
        val working = FakeSpanRollupRule("b") { listOf(null) }
        val payload = SessionPartPayload(spans = listOf(a1, b1), spanSnapshots = listOf(a2))

        val expected = SessionPartPayload(spans = listOf(a1), spanSnapshots = listOf(a2))
        assertEquals(expected, createRollup(throwing, wrongSize, working).rollup(payload))
        val errorType = SdkErrorType.SpanRollupFail.toString()
        assertEquals(listOf(errorType, errorType), errorHandler.sdkErrorMessages.map { it.msg })
    }

    private fun createRollup(vararg rules: SpanRollupRule) = SpanRollup(rules.toList(), errorHandler)
}
