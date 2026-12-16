package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollupRule
import io.embrace.android.embracesdk.internal.payload.Span

class FakeSpanRollupRule(
    private val spanName: String,
    private val action: (List<Span>) -> List<Span?>,
) : SpanRollupRule {

    val received: MutableList<List<Span>> = mutableListOf()

    override fun appliesTo(span: Span): Boolean = span.name == spanName

    override fun rollup(spans: List<Span>): List<Span?> {
        received.add(spans)
        return action(spans)
    }
}
