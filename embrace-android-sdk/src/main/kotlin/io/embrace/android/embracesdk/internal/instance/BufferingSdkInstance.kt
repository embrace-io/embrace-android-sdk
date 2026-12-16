@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.instance

import android.content.Context
import io.embrace.android.embracesdk.UserSessionListener
import io.embrace.android.embracesdk.api.ExperimentApi
import io.embrace.android.embracesdk.api.SdkApi
import io.embrace.android.embracesdk.api.UserApi
import io.embrace.android.embracesdk.api.UserSessionApi
import io.embrace.android.embracesdk.experiments.TrackedEntry
import io.embrace.android.embracesdk.experiments.TrackedExperiment
import io.embrace.android.embracesdk.experiments.TrackedFeatureFlag
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.SdkError
import io.embrace.android.embracesdk.internal.capture.experiment.ExperimentApiCall
import io.embrace.android.embracesdk.internal.capture.experiment.ExperimentKind
import io.embrace.android.embracesdk.internal.capture.experiment.TrackedData
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.normalizeTimestampAsMillis
import io.embrace.android.embracesdk.internal.config.instrumented.InstrumentedConfigImpl
import io.embrace.android.embracesdk.internal.config.instrumented.schema.OtelLimitsConfig
import io.embrace.android.embracesdk.internal.config.resolved.ExperimentConfig
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.ErrorHandlerImpl
import io.embrace.android.embracesdk.internal.logging.SdkErrorSink
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.androidLogcat
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.logging.guardSdkCodeEach
import io.embrace.android.embracesdk.internal.otel.sdk.toAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.toAttributeValues
import io.embrace.android.embracesdk.internal.otel.spans.isDroppedAsLink
import io.embrace.android.embracesdk.internal.otel.spans.toExceptionEventAttributes
import io.embrace.android.embracesdk.session.UserSessionEventListener
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.EmbraceSpanEvent
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.spans.SpanDsl
import io.embrace.android.embracesdk.spans.TracingApi
import io.opentelemetry.kotlin.NoopOpenTelemetry
import io.opentelemetry.kotlin.OpenTelemetry

/**
 * An [SdkApi] implementation for use before the SDK has started. Calls whose effect can be applied later are buffered
 * so they can be drained into the started SDK.
 *
 * Once a group is drained subsequent calls in that group are forwarded straight to the real SDK instance. That covers a
 * call from a thread that picked up this buffer just before the SDK transitioned away from it, which must not be lost.
 * Closing, when the SDK fails or is disabled, drops every later call instead, whether or not its group was drained.
 */
internal class BufferingSdkInstance(
    private val clock: Clock,
    private val errorHandler: ErrorHandler = ErrorHandlerImpl(clock::now, ::androidLogcat),
    private val otelLimits: OtelLimitsConfig = InstrumentedConfigImpl.otelLimits,
) : SdkInstance,
    InternalSdkApi by NoopSdkInstance(clock, errorHandler, NoopSdkInstance.SDK_NOT_INITIALIZED) {

    private val completedSpanCalls = CallBuffer<TracingApi, CompletedSpanCall>()
    private val experimentCalls = CallBuffer<ExperimentApi, ExperimentApiCall>()
    private val userSessionListeners = CallBuffer<UserSessionApi, UserSessionListenerCall>()
    private val userIdentifierCalls = CallBuffer<UserApi, UserIdentifierCall>()

    @Volatile
    private var bufferedSpanCount = 0
    private var bufferedExperimentEntryCount = 0

    @Volatile
    var applicationInitStartMs: Long? = null
        private set

    @Volatile
    private var closed = false

    fun drainCompletedSpans(target: TracingApi) {
        completedSpanCalls.drain(target) { calls ->
            errorHandler.guardSdkCodeEach(SdkErrorType.PublicApiFail, calls) { call ->
                target.recordCompletedSpan(
                    call.name,
                    call.startTimeMs,
                    call.endTimeMs,
                    call.errorCode,
                    call.parent,
                    call.action,
                )
            }
        }
    }

    fun drainExperimentCalls(target: ExperimentApi, replay: (List<ExperimentApiCall>) -> Unit) {
        experimentCalls.drain(target) { calls -> errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) { replay(calls) } }
    }

    fun drainUserSessionListeners(target: UserSessionApi) {
        userSessionListeners.drain(target) { calls ->
            errorHandler.guardSdkCodeEach(SdkErrorType.PublicApiFail, calls) { call ->
                when (call) {
                    is UserSessionListenerCall.Add -> target.addUserSessionListener(call.listener)
                    is UserSessionListenerCall.RemoveEvent -> target.removeUserSessionEventListener(call.listener)
                }
            }
        }
    }

    fun drainUserIdentifier(target: UserApi) {
        userIdentifierCalls.drain(target) { calls ->
            errorHandler.guardSdkCode(SdkErrorType.PublicApiFail) { target.userIdentifier = calls.last().value }
        }
    }

    /**
     * Sends buffered SDK errors to [destination], or discards them & stops capture if it is null.
     */
    fun drainSdkErrors(destination: TelemetryDestination?) {
        if (closed) {
            return
        }
        errorHandler.drain(
            destination?.let {
                SdkErrorSink { snapshot ->
                    it.addLog(
                        schemaType = SdkError(snapshot),
                        severity = LogSeverity.Error,
                        message = "",
                        isPrivate = true,
                        timestampMs = snapshot.timestampMs,
                    )
                }
            },
        )
    }

    override fun enable(context: Context) {}

    override fun onEnabled() {}

    override fun onTransition(buffer: BufferingSdkInstance) {}

    // nothing is persisted, so there is nothing to delete beyond what closing discards
    override fun disable() = close()

    override fun close() {
        closed = true
        completedSpanCalls.close()
        experimentCalls.close()
        userSessionListeners.close()
        userIdentifierCalls.close()
    }

    override var userIdentifier: String?
        get() = userIdentifierCalls.submit(buffer = { null }, forward = { it.userIdentifier })
        set(value) {
            userIdentifierCalls.submit(
                buffer = { calls ->
                    calls.clear()
                    calls.add(UserIdentifierCall(value))
                },
                forward = { it.userIdentifier = value },
            )
        }

    @Deprecated("Register in Embrace.start(context) { userSession { addListener(listener) } } instead.")
    override fun addUserSessionListener(listener: UserSessionListener) {
        userSessionListeners.submit(
            buffer = { calls ->
                val call = UserSessionListenerCall.Add(listener)
                if (call !in calls) {
                    calls.add(call)
                }
            },
            forward = { it.addUserSessionListener(listener) },
        )
    }

    override fun removeUserSessionEventListener(listener: UserSessionEventListener) {
        userSessionListeners.submit(
            buffer = { calls ->
                val call = UserSessionListenerCall.RemoveEvent(listener)
                if (call !in calls) {
                    calls.add(call)
                }
            },
            forward = { it.removeUserSessionEventListener(listener) },
        )
    }

    @Deprecated("Use removeUserSessionEventListener() with a UserSessionEventListener instead.")
    override fun removeUserSessionListener(listener: UserSessionListener) {
        userSessionListeners.submit(
            buffer = { calls -> calls.remove(UserSessionListenerCall.Add(listener)) },
            forward = { it.removeUserSessionListener(listener) },
        )
    }

    @Deprecated("Use recordCompletedSpan() with action instead.")
    override fun recordCompletedSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCode?,
        parent: io.embrace.android.embracesdk.context.SpanContext?,
        attributes: Map<String, Any>,
        events: List<EmbraceSpanEvent>,
    ): Boolean = super<InternalSdkApi>.recordCompletedSpan(name, startTimeMs, endTimeMs, errorCode, parent, attributes, events)

    override fun recordCompletedSpan(
        name: String,
        startTimeMs: Long,
        endTimeMs: Long,
        errorCode: ErrorCode?,
        parent: io.embrace.android.embracesdk.context.SpanContext?,
        action: (SpanDsl.() -> Unit)?,
    ): Boolean {
        if (!canRecordSpan(startTimeMs, endTimeMs, parent)) {
            return false
        }
        if (completedSpanCalls.target == null && bufferedSpanCount >= MAX_BUFFERED_SPAN_CALLS) {
            return false
        }
        val recorded = action?.let { SpanDslRecorder(clock, otelLimits).apply(it).replay() }
        return completedSpanCalls.submit(
            buffer = { calls ->
                if (bufferedSpanCount >= MAX_BUFFERED_SPAN_CALLS) {
                    false
                } else {
                    val call = CompletedSpanCall(
                        name = name,
                        startTimeMs = startTimeMs,
                        endTimeMs = endTimeMs,
                        errorCode = errorCode,
                        parent = parent,
                        action = recorded,
                    )
                    bufferedSpanCount++
                    calls.add(call)
                    true
                }
            },
            forward = { it.recordCompletedSpan(name, startTimeMs, endTimeMs, errorCode, parent, recorded) },
        ) ?: false
    }

    /**
     * False if the started SDK would reject the span: it ends before it starts, or its Embrace parent has not started.
     */
    private fun canRecordSpan(
        startTimeMs: Long,
        endTimeMs: Long,
        parent: io.embrace.android.embracesdk.context.SpanContext?,
    ): Boolean = startTimeMs.normalizeTimestampAsMillis() <= endTimeMs.normalizeTimestampAsMillis() &&
        (parent !is EmbraceSpan || parent.isValid)

    override fun applicationInitStart() {
        if (!closed && applicationInitStartMs == null) {
            applicationInitStartMs = clock.now()
        }
    }

    override fun getSdkCurrentTimeMs(): Long = clock.now()

    override fun getOpenTelemetry(): OpenTelemetry = NoopOpenTelemetry

    // avoid default implementations getting delegate to the no-op instance - route explicitly

    override fun trackExperiment(id: String, variant: String?, startedAtMs: Long?) {
        trackExperiments(listOf(createExperiment(id, variant, startedAtMs)))
    }

    override fun untrackExperiment(id: String, endedAtMs: Long?) {
        untrackExperiments(listOf(id), endedAtMs)
    }

    override fun trackFeatureFlag(id: String, variant: String?, startedAtMs: Long?) {
        trackFeatureFlags(listOf(createFeatureFlag(id, variant, startedAtMs)))
    }

    override fun untrackFeatureFlag(id: String, endedAtMs: Long?) {
        untrackFeatureFlags(listOf(id), endedAtMs)
    }

    override fun trackExperiments(experiments: List<TrackedExperiment>) {
        experimentCalls.submit(
            buffer = { calls -> track(calls, experiments, ExperimentKind.Experiment) },
            forward = { it.trackExperiments(experiments) },
        )
    }

    override fun untrackExperiments(ids: List<String>, endedAtMs: Long?) {
        experimentCalls.submit(
            buffer = { calls -> untrack(calls, ids, ExperimentKind.Experiment, endedAtMs) },
            forward = { it.untrackExperiments(ids, endedAtMs) },
        )
    }

    override fun trackFeatureFlags(flags: List<TrackedFeatureFlag>) {
        experimentCalls.submit(
            buffer = { calls -> track(calls, flags, ExperimentKind.FeatureFlag) },
            forward = { it.trackFeatureFlags(flags) },
        )
    }

    override fun untrackFeatureFlags(ids: List<String>, endedAtMs: Long?) {
        experimentCalls.submit(
            buffer = { calls -> untrack(calls, ids, ExperimentKind.FeatureFlag, endedAtMs) },
            forward = { it.untrackFeatureFlags(ids, endedAtMs) },
        )
    }

    private fun track(calls: MutableList<ExperimentApiCall>, entries: List<TrackedEntry>, kind: ExperimentKind) {
        val admitted = admitExperimentEntries(entries) ?: return
        val call = ExperimentApiCall.Track(
            admitted.map { entry ->
                TrackedData(
                    kind = kind,
                    id = entry.id,
                    startTimeMs = entry.startedAtMs ?: clock.now(),
                    variant = entry.variant,
                )
            },
        )
        bufferedExperimentEntryCount += admitted.size
        calls.add(call)
    }

    private fun untrack(calls: MutableList<ExperimentApiCall>, ids: List<String>, kind: ExperimentKind, endedAtMs: Long?) {
        val admitted = admitExperimentEntries(ids) ?: return
        val call = ExperimentApiCall.Untrack(kind, admitted, endedAtMs ?: clock.now())
        bufferedExperimentEntryCount += admitted.size
        calls.add(call)
    }

    /**
     * Returns a copy of the entries that fit under the buffer's cap, or null if none do.
     */
    private fun <T> admitExperimentEntries(entries: List<T>): List<T>? {
        val remaining = MAX_BUFFERED_EXPERIMENT_ENTRIES - bufferedExperimentEntryCount
        if (entries.isEmpty() || remaining <= 0) {
            return null
        }
        return entries.take(remaining)
    }

    private class UserIdentifierCall(val value: String?)

    // an event listener removal is replayed after the listeners registered by Embrace.start(), so it can remove one
    private sealed interface UserSessionListenerCall {
        data class Add(val listener: UserSessionListener) : UserSessionListenerCall
        data class RemoveEvent(val listener: UserSessionEventListener) : UserSessionListenerCall
    }

    private class CompletedSpanCall(
        val name: String,
        val startTimeMs: Long,
        val endTimeMs: Long,
        val errorCode: ErrorCode?,
        val parent: io.embrace.android.embracesdk.context.SpanContext?,
        val action: (SpanDsl.() -> Unit)?,
    )

    /**
     * Captures what an action does so it can be replayed later, using the current time for events without a timestamp.
     * Exceptions are replayed as exception events so they keep the time they were recorded at.
     */
    private class SpanDslRecorder(
        private val clock: Clock,
        private val limits: OtelLimitsConfig,
    ) : SpanDsl {
        private val attributes = LinkedHashMap<String, Any>()
        private val events = mutableListOf<SpanDsl.() -> Unit>()
        private val links = mutableListOf<SpanDsl.() -> Unit>()

        override fun setAttribute(key: String, value: Any): Boolean {
            if (key.isBlank() || attributes.size >= limits.getMaxCustomAttributeCount()) {
                return false
            }
            attributes[key] = value.toAttributeValue()
            return true
        }

        override fun addLink(
            linkedSpanContext: io.embrace.android.embracesdk.context.SpanContext,
            attributes: Map<String, Any>,
        ): Boolean {
            if (linkedSpanContext !is EmbraceSpan && linkedSpanContext.isDroppedAsLink(attributes)) {
                return false
            }
            if (links.size >= limits.getMaxCustomLinkCount()) {
                return false
            }
            val copy = attributes.toAttributeValues()
            links.add { addLink(linkedSpanContext, copy) }
            return true
        }

        override fun addEvent(name: String, timestampMs: Long?, attributes: Map<String, Any>): Boolean {
            if (events.size >= limits.getMaxCustomEventCount()) {
                return false
            }
            val time = timestampMs ?: clock.now()
            val copy = attributes.toAttributeValues()
            events.add { addEvent(name, time, copy) }
            return true
        }

        override fun recordException(exception: Throwable, attributes: Map<String, Any>): Boolean {
            if (events.size >= limits.getMaxCustomEventCount()) {
                return false
            }
            return addEvent(limits.getExceptionEventName(), null, attributes + exception.toExceptionEventAttributes())
        }

        fun replay(): SpanDsl.() -> Unit = {
            attributes.forEach { (key, value) -> setAttribute(key, value) }
            events.forEach { it() }
            links.forEach { it() }
        }
    }

    /**
     * Buffers calls of type [C] until [drain] supplies a target of type [T], after which calls are forwarded to that
     * instead.
     */
    private class CallBuffer<T : Any, C : Any> : AutoCloseable {
        // properties not private to avoid synthetic accessors
        val lock = Any()

        var calls = mutableListOf<C>()
            private set

        @Volatile
        var target: T? = null
            private set

        @Volatile
        var closed: Boolean = false
            private set

        /**
         * Calls [forward] with the target if one has been set. Otherwise, calls [buffer] with the buffered calls.
         * Returns null without calling either once closed.
         */
        inline fun <R> submit(buffer: (MutableList<C>) -> R, forward: (T) -> R): R? {
            if (closed) {
                return null
            }
            val current = target ?: synchronized(lock) {
                if (closed) {
                    return null
                }
                target ?: return buffer(calls)
            }
            return forward(current)
        }

        /**
         * Passes the buffered calls to [replay], then forwards all later calls to [target]. Has no effect once closed.
         */
        fun drain(target: T, replay: (List<C>) -> Unit) {
            while (true) {
                val batch = synchronized(lock) {
                    if (closed) {
                        return
                    }
                    if (calls.isEmpty()) {
                        this.target = target
                        return
                    }
                    calls.also { calls = mutableListOf() }
                }
                replay(batch)
            }
        }

        /**
         * Discards the buffered calls, after which calls are dropped rather than buffered or forwarded.
         */
        override fun close() {
            synchronized(lock) {
                closed = true
                target = null
                calls = mutableListOf()
            }
        }
    }

    private companion object {
        private const val MAX_BUFFERED_SPAN_CALLS = 1000
        private const val MAX_BUFFERED_EXPERIMENT_ENTRIES = ExperimentConfig.MAX_COUNT_LIMIT
    }
}
