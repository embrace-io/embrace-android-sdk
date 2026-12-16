package io.embrace.android.embracesdk.internal.delivery.rollup

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span

/**
 * Applies each of [rules] in order. A rule that fails is reported and leaves its spans unchanged.
 */
class SpanRollup(
    private val rules: List<SpanRollupRule>,
    private val errorHandler: ErrorHandler,
) {

    /**
     * Rolls up [spans], keeping their order. Returns the same instance if nothing changed.
     */
    fun rollup(spans: List<Span>): List<Span> {
        val result = applyRules(spans)
        return when {
            result === spans -> spans
            else -> result.filterNotNull()
        }
    }

    /**
     * Rolls up the completed spans and snapshots in [payload] as one group, keeping each span in its original collection
     * and order. Returns the same instance if nothing changed.
     */
    fun rollup(payload: SessionPartPayload): SessionPartPayload {
        val completed = payload.spans.orEmpty()
        val all = completed + payload.spanSnapshots.orEmpty()
        val result = applyRules(all)
        if (result === all) {
            return payload
        }
        return payload.copy(
            spans = payload.spans?.let { result.subList(0, completed.size).filterNotNull() },
            spanSnapshots = payload.spanSnapshots?.let { result.subList(completed.size, result.size).filterNotNull() },
        )
    }

    /**
     * Returns a list the same size as [spans] where a removed span is null, or the same instance if nothing changed.
     */
    private fun applyRules(spans: List<Span>): List<Span?> {
        var current: List<Span?> = spans
        rules.forEach { rule ->
            current = errorHandler.guardSdkCode(SdkErrorType.SpanRollupFail, current) { applyRule(rule, current) }
        }
        return current
    }

    private fun applyRule(rule: SpanRollupRule, spans: List<Span?>): List<Span?> {
        val indices = mutableListOf<Int>()
        val input = mutableListOf<Span>()
        spans.forEachIndexed { index, span ->
            if (span != null && rule.appliesTo(span)) {
                indices.add(index)
                input.add(span)
            }
        }
        if (input.isEmpty()) {
            return spans
        }

        val output = rule.rollup(input)
        check(output.size == input.size) { "Rollup rule returned ${output.size} spans for ${input.size}" }
        if (input.indices.all { output[it] === input[it] }) {
            return spans
        }
        return spans.toMutableList().apply {
            indices.forEachIndexed { i, index -> this[index] = output[i] }
        }
    }
}
