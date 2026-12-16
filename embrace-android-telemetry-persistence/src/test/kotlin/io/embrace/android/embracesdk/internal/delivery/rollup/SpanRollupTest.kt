package io.embrace.android.embracesdk.internal.delivery.rollup

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeSpanRollupRule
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
        assertEquals(expected, createRollup(rule).rollup(payload, complete = true))
        assertEquals(listOf(listOf(a1, a2, a3)), rule.received)
    }

    @Test
    fun `absent collection stays absent when the other changes`() {
        val rollup = createRollup(FakeSpanRollupRule("a") { listOf(null) })

        val completedOnly = rollup.rollup(SessionPartPayload(spans = listOf(a1)), complete = true)
        assertEquals(emptyList<Span>(), completedOnly.spans)
        assertNull(completedOnly.spanSnapshots)

        val snapshotsOnly = rollup.rollup(SessionPartPayload(spanSnapshots = listOf(a1)), complete = true)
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
        assertSame(payload, rollup.rollup(payload, complete = true))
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
        assertEquals(expected, createRollup(throwing, wrongSize, working).rollup(payload, complete = true))
        val errorType = SdkErrorType.SpanRollupFail.toString()
        assertEquals(listOf(errorType, errorType), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `incomplete payload reuses the last result until the spans a rule applies to change`() {
        val ruleA = FakeSpanRollupRule("a") { spans -> spans.map { it.copy(traceId = "changed") } }
        val ruleB = FakeSpanRollupRule("b") { it }
        val rollup = createRollup(ruleA, ruleB)
        val first = rollup.rollup(SessionPartPayload(spans = listOf(a1, b1)), complete = false)

        // unrelated spans and rebuilt collections do not matter, only the instances each rule receives
        val second = rollup.rollup(SessionPartPayload(spans = listOf(a1, b1, b2)), complete = false)
        assertSame(first.spans?.first(), second.spans?.first())
        assertEquals(listOf(listOf(a1)), ruleA.received)
        assertEquals(listOf(listOf(b1), listOf(b1, b2)), ruleB.received)

        // an added span, an equal copy of a span and a new order all count as changes
        val copy = a1.copy()
        rollup.rollup(SessionPartPayload(spans = listOf(a1, a2)), complete = false)
        rollup.rollup(SessionPartPayload(spans = listOf(copy, a2)), complete = false)
        rollup.rollup(SessionPartPayload(spans = listOf(a2, copy)), complete = false)
        assertEquals(listOf(listOf(a1), listOf(a1, a2), listOf(copy, a2), listOf(a2, copy)), ruleA.received)
    }

    @Test
    fun `complete payload clears the last result`() {
        val rule = FakeSpanRollupRule("a") { listOf(null) }
        val rollup = createRollup(rule)
        val payload = SessionPartPayload(spans = listOf(a1))

        rollup.rollup(payload, complete = false)
        rollup.rollup(payload, complete = true)
        assertEquals(1, rule.received.size)

        rollup.rollup(payload, complete = true)
        rollup.rollup(payload, complete = false)
        assertEquals(3, rule.received.size)
    }

    @Test
    fun `failed rule runs again for the same spans`() {
        var fail = true
        val rule = FakeSpanRollupRule("a") { if (fail) error("failed") else listOf(null) }
        val rollup = createRollup(rule)
        val payload = SessionPartPayload(spans = listOf(a1))

        assertSame(payload, rollup.rollup(payload, complete = false))
        fail = false
        assertEquals(emptyList<Span>(), rollup.rollup(payload, complete = false).spans)
    }

    private fun createRollup(vararg rules: SpanRollupRule) = SpanRollup(rules.toList(), errorHandler)
}
