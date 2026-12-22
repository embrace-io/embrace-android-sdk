package io.embrace.android.embracesdk.spans

/**
 * Defines how the span should terminate automatically
 */
public sealed class AutoTerminationMode {

    /**
     * The span will not terminate automatically
     */
    public object None : AutoTerminationMode()

    /**
     * The span will terminate when the app goes to the background, along with every span started under it. Only the
     * mode of a trace's root span counts: a span whose parent is another Embrace span terminates on background only when
     * its root is set to [OnBackground], whatever its own mode, so setting [OnBackground] on a child span has no effect.
     * A span is a root when it has no parent, or when its parent does not resolve to an Embrace span: a remote parent,
     * or the span context of a span that ended in an earlier session part. Pass the parent span itself to keep a child
     * started later under its root. A span started through the SDK's OpenTelemetry API is a root with no auto
     * termination mode, so neither it nor any span started under it terminates on background.
     */
    public object OnBackground : AutoTerminationMode()

    /**
     * The span will be stopped with a failure error code once [timeoutMs] has elapsed since it started.
     * A [timeoutMs] of zero or less is treated as [None].
     */
    public class Timeout(
        /** The timeout in milliseconds. */
        public val timeoutMs: Long,
    ) : AutoTerminationMode() {

        /** Timeouts are equal when their [timeoutMs] match. */
        override fun equals(other: Any?): Boolean = other is Timeout && other.timeoutMs == timeoutMs

        /** Hash of [timeoutMs]. */
        override fun hashCode(): Int = timeoutMs.hashCode()

        /** A debug representation of the timeout. */
        override fun toString(): String = "Timeout(timeoutMs=$timeoutMs)"
    }

    /** Deprecated upper-case aliases for the modes. */
    public companion object {
        // Getters, not @JvmField: a field would read null if None/OnBackground initialise before this class.

        /**
         * The span will not terminate automatically
         */
        @Deprecated("Use AutoTerminationMode.None", ReplaceWith("AutoTerminationMode.None"))
        @JvmStatic
        public val NONE: AutoTerminationMode get() = None

        /**
         * The span will terminate when the app goes to the background, as [OnBackground] describes
         */
        @Deprecated("Use AutoTerminationMode.OnBackground", ReplaceWith("AutoTerminationMode.OnBackground"))
        @JvmStatic
        public val ON_BACKGROUND: AutoTerminationMode get() = OnBackground
    }
}
