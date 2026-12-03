package io.embrace.android.embracesdk.internal.otel.state

/**
 * What the app's own OpenTelemetry processors and exporters are given of state on a span.
 */
enum class StateRendering(private val configValue: String) {

    /** Two sequence numbers on each span, which the change events the app's log receivers get resolve. */
    ASSOCIATION("association"),

    /** Sequence numbers plus all state values at span start and the changed values at span end. */
    VERBOSE("verbose"),
    ;

    companion object {

        /**
         * The rendering for an app that added [hasLogReceivers] and [hasSpanReceivers], or null if it added nothing to
         * render for. [configured] is what the app's config file asks for: a value this SDK does not know is no choice.
         *
         * By default, log receivers imply sequence numbers only, since the same app also gets the events that resolve
         * them. An app that only receives spans gets no events, so two numbers would tell it nothing: it gets values.
         */
        fun of(configured: String?, hasLogReceivers: Boolean, hasSpanReceivers: Boolean): StateRendering? = when {
            !hasLogReceivers && !hasSpanReceivers -> null
            else -> entries.firstOrNull { it.configValue == configured } ?: if (hasLogReceivers) ASSOCIATION else VERBOSE
        }
    }
}
