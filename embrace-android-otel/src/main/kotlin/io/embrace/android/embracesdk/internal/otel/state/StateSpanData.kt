package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.tracing.data.SpanData

/**
 * SpanData for the app's exporters with verbose state values merged into its attributes.
 */
internal class StateSpanData(
    private val delegate: SpanData,
    private val stateAttributes: Map<String, Any>,
) : SpanData by delegate {

    override val attributes: Map<String, Any> = delegate.attributes + stateAttributes
}
