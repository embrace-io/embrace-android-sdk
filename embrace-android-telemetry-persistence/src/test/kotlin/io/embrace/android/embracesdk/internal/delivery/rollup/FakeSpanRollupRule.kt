package io.embrace.android.embracesdk.internal.delivery.rollup

import io.embrace.android.embracesdk.internal.payload.Span

internal class FakeSpanRollupRule(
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
