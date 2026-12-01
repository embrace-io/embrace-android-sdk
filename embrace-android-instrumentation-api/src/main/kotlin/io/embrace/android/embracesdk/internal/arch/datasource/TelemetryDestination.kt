package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.state.DeadProcessStamp

/**
 * Declares functions for capturing telemetry.
 */
interface TelemetryDestination {

    /**
     * Captures a log.
     */
    fun addLog(
        schemaType: SchemaType,
        severity: LogSeverity,
        message: String,
        isPrivate: Boolean = false,
        timestampMs: Long? = null,
    )

    /**
     * Captures a log about a process that has died, stamped with what that process recorded of state, if anything.
     */
    fun addLogAboutDeadProcess(
        schemaType: SchemaType,
        severity: LogSeverity,
        message: String,
        timestampMs: Long,
        stamp: DeadProcessStamp?,
    ) {
        addLog(schemaType, severity, message, timestampMs = timestampMs)
    }

    /**
     * Add a span event for the given [schemaType] to the session part span. If [startTimeMs] is null, the
     * current time will be used. Returns true if the event was added, otherwise false.
     */
    fun addSessionPartEvent(schemaType: SchemaType, startTimeMs: Long): Boolean

    /**
     * Add the given key-value pair as an Attribute to the session part span
     */
    fun addSessionPartAttribute(key: String, value: String)

    /**
     * Remove the attribute with the given key
     */
    fun removeSessionPartAttribute(key: String)

    /**
     * Starts a new span with the given parameters. A parent not created by this SDK is used when both [parentTraceId]
     * and [parentSpanId] are supplied.
     */
    fun startSpanCapture(
        schemaType: SchemaType,
        startTimeMs: Long,
        name: String = schemaType.fixedObjectName,
        parentSpanId: String? = null,
        parentTraceId: String? = null,
        autoTerminate: Boolean = false,
        private: Boolean = false,
        timeoutMs: Long? = null,
    ): SpanToken

    /**
     * Starts a new span with the given [name] and [startTimeMs].
     */
    fun startSpanCapture(
        name: String,
        startTimeMs: Long,
        parent: SpanToken? = null,
        type: EmbType = EmbType.Performance.Default,
        private: Boolean = false,
    ): SpanToken

    /**
     * Start a recording the given [SchemaType.State] for the current session
     */
    fun <T : Any> startSessionPartStateCapture(state: SchemaType.State<T>): SessionPartStateToken<T>

    /**
     * Records a span that has already completed.
     */
    fun recordCompletedSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCodeAttribute? = null,
        parent: SpanToken? = null,
        type: EmbType = EmbType.Performance.Default,
        internal: Boolean = true,
        private: Boolean = false,
        attributes: Map<String, Any> = emptyMap(),
        events: List<SpanEvent> = emptyList(),
    )

    /**
     * Notify the SDK that the current session has updated telemetry or metadata
     */
    var sessionUpdateAction: (() -> Unit)?

    /**
     * Function that returns a snapshot of all of the current values of registered instances of [StateDataSource] as a name-value pair
     */
    var currentStatesProvider: () -> Map<String, Any>
}
