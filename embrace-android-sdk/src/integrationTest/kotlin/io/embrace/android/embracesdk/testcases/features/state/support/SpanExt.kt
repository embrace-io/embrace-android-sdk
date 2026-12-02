package io.embrace.android.embracesdk.testcases.features.state.support

import io.embrace.android.embracesdk.internal.payload.Span

internal fun Span.attributeValue(key: String): String? = attributes?.singleOrNull { it.key == key }?.data

/**
 * Every state's value at [sequence], worked out from this change log alone: its opening values with each listed change up to
 * that number applied.
 */
internal fun Span.valuesAt(sequence: Long): Map<String, String> {
    val values = LinkedHashMap<String, String>()
    attributes.orEmpty().forEach { attribute ->
        val key = checkNotNull(attribute.key)
        if (key.startsWith("emb.app.state.initial_value.")) {
            values[key.removePrefix("emb.app.state.initial_value.")] = checkNotNull(attribute.data)
        }
    }
    events.orEmpty().forEach { event ->
        val attributes = checkNotNull(event.attributes).associate { it.key to it.data }
        if (checkNotNull(attributes["emb.app.state.seq"]).toLong() <= sequence) {
            values[checkNotNull(event.name).removePrefix("emb-state-")] = checkNotNull(attributes["emb.app.state.new_value"])
        }
    }
    return values
}

internal fun Span.eventSequences(): List<Long> = events.orEmpty().map { event ->
    checkNotNull(event.attributes?.single { it.key == "emb.app.state.seq" }?.data).toLong()
}

internal fun Span.eventsOf(state: String): List<Map<String?, String?>> = events.orEmpty()
    .filter { it.name == "emb-state-$state" }
    .map { event -> checkNotNull(event.attributes).associate { it.key to it.data } }

/**
 * The last number a part's change log reached: where it opened, plus what it lists, plus what it counts and does not list.
 */
internal fun Span.closingSequence(): Long =
    checkNotNull(attributeValue("emb.app.state.initial_seq")).toLong() + events.orEmpty().size +
        (attributeValue("emb.app.state.dropped_changes")?.toLong() ?: 0L)

internal fun Span.notInSessionTotal(): Long = attributes.orEmpty()
    .filter { checkNotNull(it.key).startsWith("emb.app.state.not_in_session_count.") }
    .sumOf { checkNotNull(it.data).toLong() }
