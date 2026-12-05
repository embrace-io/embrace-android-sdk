@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.arch.attrs.EmbraceAttribute
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEvent
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEventImpl
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.LinkType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.clock.normalizeTimestampAsMillis
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.payload.toPayloadString
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.otel.sdk.setEmbraceAttribute
import io.embrace.android.embracesdk.internal.otel.state.SpanStateLink
import io.embrace.android.embracesdk.internal.otel.state.SpanStateLinker
import io.embrace.android.embracesdk.internal.otel.toEmbracePayload
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Link
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.truncatedStacktraceText
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.ErrorCode
import io.opentelemetry.kotlin.Clock
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.SpanContext
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.StatusData
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

class EmbraceSpanFactoryImpl(
    openTelemetryClock: Clock,
    spanRepository: SpanRepository,
    dataValidator: DataValidator,
    stopCallback: ((spanId: String) -> Unit)? = null,
    redactionFunction: ((key: String, value: String) -> String)? = null,
    telemetryService: InternalTelemetryService,
    errorHandler: ErrorHandler,
    stateLinkerProvider: () -> SpanStateLinker? = { null },
) : EmbraceSpanFactory {

    private val deps = SpanDependencies(
        openTelemetryClock = openTelemetryClock,
        spanRepository = spanRepository,
        dataValidator = dataValidator,
        stopCallback = stopCallback,
        redactionFunction = redactionFunction,
        telemetryService = telemetryService,
        errorHandler = errorHandler,
        stateLinkerProvider = stateLinkerProvider,
    )

    override fun create(otelSpanStartArgs: OtelSpanStartArgs): EmbraceSdkSpan = EmbraceSpanImpl(
        otelSpanStartArgs = otelSpanStartArgs,
        deps = deps,
    )
}

/**
 * Optimization so that each span only carries a single reference in memory rather than one for
 * each field
 */
private class SpanDependencies(
    val openTelemetryClock: Clock,
    val spanRepository: SpanRepository,
    val dataValidator: DataValidator,
    val stopCallback: ((spanId: String) -> Unit)?,
    val redactionFunction: ((key: String, value: String) -> String)?,
    val telemetryService: InternalTelemetryService,
    val errorHandler: ErrorHandler,
    stateLinkerProvider: () -> SpanStateLinker?,
) {
    /**
     * Links spans to the changes of state, or null where state is not journaled. It is asked for when the first
     * span starts, as what makes it is built after this is.
     */
    val stateLinker: SpanStateLinker? by lazy(stateLinkerProvider)
}

private const val SPAN_LINK_TELEMETRY_TYPE = "span_link"
private const val SPAN_EVENT_TELEMETRY_TYPE = "span_event"

/**
 * Sentinel for a start/end time that has not been recorded.
 */
private const val UNSET_TIME = 0L

/**
 * Sentinel for a span that is not linked to the changes of state: it has not started, state is not journaled, or
 * what held at its start is not known.
 */
private const val NOT_LINKED = -1L

/**
 * Initial capacity for the lazily created event/link collections that aims
 * for a reasonable capacity most spans wouldn't fill.
 */
private const val INITIAL_COLLECTION_CAPACITY = 4

// StatusData is immutable, so the description-less error status can be shared rather than allocated per span
private val ERROR_STATUS = StatusData.Error(null)

private class EmbraceSpanImpl(
    otelSpanStartArgs: OtelSpanStartArgs,
    private val deps: SpanDependencies,
) : EmbraceSdkSpan {
    private val internal: Boolean = otelSpanStartArgs.internal

    // Retained only until the span starts, then released to avoid duplicating data already
    // copied into this span's own fields (attributes, name, etc.) and to drop the retained
    // tracer/openTelemetry references.
    private var startArgs: OtelSpanStartArgs? = otelSpanStartArgs

    private val startedSpan: AtomicReference<Span?> = AtomicReference(null)

    // stored as primitives rather than nullable Longs to avoid boxing
    @Volatile
    private var spanStartTimeMs: Long = otelSpanStartArgs.startTimeMs ?: UNSET_TIME

    @Volatile
    private var spanEndTimeMs: Long = UNSET_TIME

    @Volatile
    private var discarded: Boolean = false

    // the latest state change's number as of this span's start, where 0 is a start before the first change
    @Volatile
    private var stateStartNumber: Long = NOT_LINKED

    // held only while the span runs, and only where the app is shown each state's value on a span
    @Volatile
    private var stateLink: SpanStateLink? = null

    override val terminationMode: SpanTerminationMode = otelSpanStartArgs.terminationMode

    override val autoTerminationMode: AutoTerminationMode get() = terminationMode.toAutoTerminationMode()

    private var spanName: String = validateName(otelSpanStartArgs.initialSpanName)
        set(name) {
            field = validateName(name)
        }

    @Volatile
    private var currentStatus: StatusData = StatusData.Unset

    override var status: StatusData
        get() = currentStatus
        set(value) = guard(Unit) {
            if (setSpanStatus(value) && spanStarted()) {
                notifyChanged()
            }
        }

    private fun setSpanStatus(value: StatusData): Boolean {
        synchronized(startedSpan) {
            if (spanStarted() && !isRecording) {
                return false
            }
            startedSpan.get()?.setStatus(value)
            currentStatus = value
        }
        return true
    }

    /**
     * Guards mutation and snapshotting of the lazily created event/link collections and their counters.
     *
     * Deliberately not [startedSpan]: adding an event must not block behind a stop(), which holds
     * [startedSpan] while it copies every event and link onto the OTel span. Keeping the monitors
     * distinct also means a stop() that links into another span can never form a cycle.
     *
     * Lock order is always [startedSpan] then [collectionLock], never the reverse. Nothing invoked while
     * holding [collectionLock] may acquire [startedSpan].
     */
    private val collectionLock = Any()

    // Created on first successful add, as most spans never record an event or a link, and nulled out once
    // the span stops. Plain ArrayList rather than ConcurrentLinkedQueue: a queue node costs 16 bytes per
    // element against ~4 for an array slot, and every read and write is already serialised by
    // collectionLock.
    private var systemEvents: MutableList<SpanEvent>? = null

    private var customEvents: MutableList<SpanEvent>? = null

    private var systemLinks: MutableList<EmbraceLinkData>? = null

    private var customLinks: MutableList<EmbraceLinkData>? = null

    private val systemAttributes = ConcurrentHashMap<String, Any>(otelSpanStartArgs.embraceAttributes.size).apply {
        otelSpanStartArgs.embraceAttributes.forEach { put(it.key, it.value) }
    }
    private val customAttributes = ConcurrentHashMap<String, Any>()

    // Counted separately rather than read from the lists so the "already at the limit" fast path can skip
    // the lock. Plain volatile Ints rather than AtomicIntegers saves four objects per span: every write
    // happens under collectionLock, and the unsynchronized read is only a fast path for a limit that can
    // never decrease. Do not substitute List.size here, as that is a non-volatile field that can be
    // observed mid-grow().
    @Volatile
    private var systemEventCount: Int = 0

    @Volatile
    private var customEventCount: Int = 0

    @Volatile
    private var systemLinkCount: Int = 0

    @Volatile
    private var customLinkCount: Int = 0

    private val parentContext = otelSpanStartArgs.parentContext

    override val parent: EmbraceSpan? = parentContext.getEmbraceSpan()

    override val spanContext: SpanContext?
        get() = startedSpan.get()?.spanContext

    override val traceId: String?
        get() = spanContext?.traceId

    override val spanId: String?
        get() = spanContext?.spanId

    override val isRecording: Boolean
        get() = !discarded && startedSpan.get()?.isRecording() == true

    override fun start(startTimeMs: Long?): Boolean = guard(false) {
        if (spanStarted()) {
            return@guard false
        }

        val requestedStartTimeMs = startTimeMs?.normalizeTimestampAsMillis() ?: spanStartTimeMs
        val attemptedStartTimeMs = if (requestedStartTimeMs > UNSET_TIME) {
            requestedStartTimeMs
        } else {
            deps.openTelemetryClock.now().nanosToMillis()
        }

        // one reading says which change the span started under, for its number and for any values it shows
        val stateLinker = deps.stateLinker
        val startState = stateLinker?.snapshotAt(attemptedStartTimeMs)
        val link = if (startState != null && stateLinker.showsValues) SpanStateLink(startState) else null

        synchronized(startedSpan) {
            val args = startArgs ?: return@guard false
            val stateNumber = startState?.sequence ?: 0
            val newSpan = if (link != null && stateLinker != null) {
                stateLinker.handOver(link) { args.startSpan(attemptedStartTimeMs, stateNumber) }
            } else {
                args.startSpan(attemptedStartTimeMs, stateNumber)
            }
            if (newSpan.isRecording()) {
                startedSpan.set(newSpan)
                startArgs = null
                stateStartNumber = startState?.sequence ?: NOT_LINKED
                stateLink = link
            } else {
                return@guard false
            }

            val started = guard(false) {
                deps.spanRepository.trackStartedEmbraceSpan(this)
                newSpan.setName(spanName)
                if (currentStatus != StatusData.Unset) {
                    newSpan.setStatus(currentStatus)
                }
                true
            }
            if (!started) {
                // the start fails after the OTel span was started, so end it, and this span with it, rather than leave the
                // OTel span recording while this one reports a failed start. If it was tracked, it is then a completed span.
                spanStartTimeMs = attemptedStartTimeMs
                spanEndTimeMs = attemptedStartTimeMs
                guard(Unit) { newSpan.end(attemptedStartTimeMs.millisToNanos()) }
                releaseRetainedData()
                return@guard false
            }

            spanStartTimeMs = attemptedStartTimeMs
        }

        notifyChanged()
        true
    }

    override fun stop(errorCode: ErrorCode?, endTimeMs: Long?): Boolean =
        stopWithErrorCode(errorCode?.toErrorCodeAttribute(), endTimeMs)

    override fun stopWithErrorCode(errorCode: ErrorCodeAttribute?, endTimeMs: Long?): Boolean = guard(false) {
        if (!isRecording) {
            return@guard false
        }
        var successful = false
        val requestedEndTimeMs = endTimeMs?.normalizeTimestampAsMillis() ?: UNSET_TIME
        val endOrNowMs = if (requestedEndTimeMs > UNSET_TIME) {
            requestedEndTimeMs
        } else {
            deps.openTelemetryClock.now().nanosToMillis()
        }

        synchronized(startedSpan) {
            if (!isRecording) {
                return@guard false
            }

            // read under the lock start() sets the start time under, so a stop racing a start clamps against the real start
            val attemptedEndTimeMs = if (endOrNowMs > spanStartTimeMs) {
                endOrNowMs
            } else {
                spanStartTimeMs
            }

            startedSpan.get()?.let { spanToStop ->
                spanId?.let { deps.stopCallback?.invoke(it) }
                if (errorCode != null) {
                    setSpanStatus(ERROR_STATUS)
                    spanToStop.setEmbraceAttribute(errorCode)
                } else if (status is StatusData.Error) {
                    spanToStop.setEmbraceAttribute(ErrorCodeAttribute.Failure)
                }

                populateAttributes(spanToStop)
                populateEvents(spanToStop)
                populateLinks(spanToStop)

                val link = linkToStateAtEnd(spanToStop, attemptedEndTimeMs)
                val stateLinker = deps.stateLinker
                if (link != null && stateLinker != null) {
                    stateLinker.handOver(link) { spanToStop.end(attemptedEndTimeMs.millisToNanos()) }
                } else {
                    spanToStop.end(attemptedEndTimeMs.millisToNanos())
                }

                successful = !isRecording
                if (successful) {
                    spanEndTimeMs = attemptedEndTimeMs
                    releaseRetainedData()
                }
            }
        }

        if (successful) {
            notifyChanged()
        }
        successful
    }

    override fun discard(): Boolean = guard(false) {
        synchronized(startedSpan) {
            if (!isRecording) {
                return@guard false
            }
            // the OTel span is never ended, so no processor or exporter sees it finish
            discarded = true
            releaseRetainedData()
        }
        deps.spanRepository.untrackEmbraceSpan(this)
        notifyChanged()
        true
    }

    /**
     * Gives a span that is linked to the changes of state the latest change number preceding [endTimeMs], while
     * the span can still be written to. It gets one only if a state changed after it started.
     *
     * @return what the span shows of state to the app, now with what held at its end, or null if it shows nothing
     */
    private fun linkToStateAtEnd(spanToStop: Span, endTimeMs: Long): SpanStateLink? {
        val stateLinker = deps.stateLinker ?: return null
        val startNumber = stateStartNumber
        if (startNumber == NOT_LINKED) {
            return null
        }
        val endState = stateLinker.snapshotAt(endTimeMs)
        if (endState != null && endState.sequence > startNumber) {
            spanToStop.setLongAttribute(StateAttributes.END_SEQUENCE, endState.sequence)
        }
        return stateLink?.also { it.end = endState }
    }

    /**
     * Once a span has stopped it has been exported to an independent [Span] payload, so its own
     * event/link collections are redundant. Drop the references to allow GC on the collections during
     * the remainder of the session part. What the span showed of state is let go with them.
     */
    private fun releaseRetainedData() {
        stateLink = null
        synchronized(collectionLock) {
            systemEvents = null
            customEvents = null
            systemLinks = null
            customLinks = null
        }
    }

    override fun addEvent(name: String, timestampMs: Long?, attributes: Map<String, String>): Boolean =
        addCustomEvent(name, timestampMs, attributes)

    override fun addCustomEvent(name: String, timestampMs: Long?, attributes: Map<String, Any>): Boolean = guard(false) {
        recordEvent(
            system = false,
            max = deps.dataValidator.otelLimitsConfig.getMaxCustomEventCount(),
        ) {
            deps.dataValidator.createTruncatedSpanEvent(
                name = name,
                timestampMs = timestampMs?.normalizeTimestampAsMillis() ?: deps.openTelemetryClock.now().nanosToMillis(),
                internal = internal,
                attributes = attributes,
            )
        }
    }

    override fun recordException(exception: Throwable, attributes: Map<String, String>): Boolean = guard(false) {
        recordEvent(
            system = false,
            max = deps.dataValidator.otelLimitsConfig.getMaxCustomEventCount(),
        ) {
            // the canonical name where the class has one, else the binary name, as an anonymous class has no canonical name
            val type = runCatching { exception.javaClass.canonicalName }.getOrNull() ?: exception.javaClass.name

            // app-defined Throwables can override getMessage()/getStackTrace() with implementations that throw
            val exceptionAttributes = try {
                buildMap {
                    put(ExceptionAttributes.EXCEPTION_TYPE, type)
                    exception.message?.let { message ->
                        put(ExceptionAttributes.EXCEPTION_MESSAGE, message)
                    }
                    put(ExceptionAttributes.EXCEPTION_STACKTRACE, exception.truncatedStacktraceText())
                }
            } catch (ignored: Throwable) {
                mapOf(ExceptionAttributes.EXCEPTION_TYPE to type)
            }

            deps.dataValidator.createTruncatedSpanEvent(
                name = deps.dataValidator.otelLimitsConfig.getExceptionEventName(),
                timestampMs = deps.openTelemetryClock.now().nanosToMillis(),
                internal = internal,
                attributes = attributes + exceptionAttributes,
            )
        }
    }

    override fun addSystemEvent(name: String, timestampMs: Long?, attributes: Map<String, Any>?): Boolean =
        recordEvent(
            system = true,
            max = deps.dataValidator.otelLimitsConfig.getMaxSystemEventCount(),
        ) {
            deps.dataValidator.createTruncatedSpanEvent(
                name = name,
                timestampMs = timestampMs?.normalizeTimestampAsMillis() ?: deps.openTelemetryClock.now().nanosToMillis(),
                internal = internal,
                attributes = attributes ?: emptyMap(),
            )
        }

    override fun getStartTimeMs(): Long? = spanStartTimeMs.takeIf { it > UNSET_TIME }

    override fun addAttribute(key: String, value: String): Boolean = addCustomAttribute(key, value)

    override fun addCustomAttribute(key: String, value: Any): Boolean = guard(false) {
        // Reserved attribute that can't be set by customers.
        // In the future, this should be expanded to more reserved attributes.
        if (key == EmbCommonAttributes.EMB_EXPERIMENTS) {
            return@guard false
        }

        // where state is journaled, the stem the SDK links a span to state under is the SDK's to write
        if (deps.stateLinker != null && key.startsWith(StateAttributes.STEM)) {
            return@guard false
        }

        val maxAttributeCount = deps.dataValidator.otelLimitsConfig.getMaxCustomAttributeCount()
        if (customAttributes.size < maxAttributeCount && key.isNotBlank()) {
            var added = false
            var changed = false
            synchronized(customAttributes) {
                if (customAttributes.size < maxAttributeCount && isRecording) {
                    val attribute = deps.dataValidator.truncateAttribute(
                        key = key,
                        value = value,
                        internal = internal,
                    )
                    changed = customAttributes.put(attribute.first, attribute.second) != attribute.second
                    added = true
                }
            }
            if (added) {
                if (changed) {
                    notifyChanged()
                }
                return@guard true
            }
        }

        deps.telemetryService.trackAppliedLimit("span_attribute", AppliedLimitType.DROP)
        false
    }

    override fun updateName(newName: String): Boolean = guard(false) {
        if (newName.isNotBlank()) {
            var updated = false
            synchronized(startedSpan) {
                if (!spanStarted() || isRecording) {
                    spanName = newName
                    startedSpan.get()?.setName(spanName)
                    updated = true
                }
            }
            if (updated) {
                if (spanStarted()) {
                    notifyChanged()
                }
                return@guard true
            }
        }

        false
    }

    override fun addSystemLink(linkedSpanContext: SpanContext, type: LinkType, attributes: Map<String, Any>): Boolean =
        recordLink(system = true, max = deps.dataValidator.otelLimitsConfig.getMaxSystemLinkCount()) {
            // built in place to avoid the vararg array and Pair that mutableMapOf(type.key to type.value) allocates
            val attrs = buildMap(attributes.size + 1) {
                put(type.key, type.value)
                putAll(attributes)
            }
            EmbraceLinkData(linkedSpanContext, attrs)
        }

    override fun addLink(linkedSpanContext: SpanContext, attributes: Map<String, String>): Boolean =
        addCustomLink(linkedSpanContext, attributes)

    override fun addCustomLink(linkedSpanContext: SpanContext, attributes: Map<String, Any>): Boolean = guard(false) {
        recordLink(system = false, max = deps.dataValidator.otelLimitsConfig.getMaxCustomLinkCount()) {
            EmbraceLinkData(linkedSpanContext, deps.dataValidator.truncateAttributes(attributes, false))
        }
    }

    override fun asNewContext(): Context? = startedSpan.get()?.run {
        return parentContext.storeSpan(this)
    }

    override fun asW3cTraceParent(): String? = startedSpan.get()?.spanContext?.run { "00-$traceId-$spanId-01" }

    override fun snapshot(): io.embrace.android.embracesdk.internal.payload.Span? {
        return if (canSnapshot()) {
            io.embrace.android.embracesdk.internal.payload.Span(
                traceId = traceId,
                spanId = spanId,
                parentSpanId = parent?.spanId
                    ?: parentContext.span.spanContext.takeIf { it.isValid }?.spanId
                    ?: OtelIds.INVALID_SPAN_ID,
                name = name(),
                startTimeNanos = spanStartTimeMs.takeIf { it > UNSET_TIME }?.millisToNanos(),
                endTimeNanos = spanEndTimeMs.takeIf { it > UNSET_TIME }?.millisToNanos(),
                status = status.toEmbracePayload(),
                events = events(),
                attributes = getAttributesPayload(),
                links = links(),
            )
        } else {
            null
        }
    }

    override fun hasEmbraceAttribute(embraceAttribute: EmbraceAttribute): Boolean =
        systemAttributes[embraceAttribute.key] == embraceAttribute.value

    override fun getSystemAttribute(key: String): Any? = systemAttributes[key]

    override fun setSystemAttribute(key: String, value: Any) {
        addSystemAttribute(key, value)
    }

    override fun addSystemAttribute(key: String, value: Any) {
        val max = deps.dataValidator.otelLimitsConfig.getMaxSystemAttributeCount()
        if (systemAttributes.containsKey(key) || systemAttributes.size < max) {
            var written = false
            var changed = false
            synchronized(systemAttributes) {
                if ((systemAttributes.containsKey(key) || systemAttributes.size < max) && mutable()) {
                    changed = systemAttributes.put(key, value) != value
                    written = true
                }
            }
            if (written) {
                if (changed && spanStarted()) {
                    notifyChanged()
                }
                return
            }
        }
        deps.telemetryService.trackAppliedLimit("span_attribute", AppliedLimitType.DROP)
    }

    override fun removeSystemAttribute(key: String) {
        var removed = false
        synchronized(systemAttributes) {
            if (mutable()) {
                removed = systemAttributes.remove(key) != null
            }
        }
        if (removed && spanStarted()) {
            notifyChanged()
        }
    }

    override fun attributes(): Map<String, Any> = systemAttributes + customAttributes.redactIfSensitive()

    override fun name(): String = synchronized(startedSpan) {
        spanName
    }

    override val spanKind: SpanKind = otelSpanStartArgs.spanKind ?: SpanKind.INTERNAL

    override fun events(): List<io.embrace.android.embracesdk.internal.payload.SpanEvent> = withEventCopies { system, custom ->
        (system + redactCustomEvents(custom)).map(SpanEvent::toEmbracePayload)
    }

    override fun links(): List<Link> = withLinkCopies { system, custom ->
        (system + redactCustomLinks(custom)).map(EmbraceLinkData::toEmbracePayload)
    }

    /**
     * Copies both event collections in a single [collectionLock] acquisition so the caller can map and
     * redact outside the lock, which matters because the redaction function is supplied by the host app.
     * Taking both at once also means a concurrent stop() cannot release one collection between the reads.
     */
    private inline fun <R> withEventCopies(
        block: (system: List<SpanEvent>, custom: List<SpanEvent>) -> R,
    ): R {
        val system: List<SpanEvent>
        val custom: List<SpanEvent>
        synchronized(collectionLock) {
            system = systemEvents?.toList().orEmpty()
            custom = customEvents?.toList().orEmpty()
        }
        return block(system, custom)
    }

    /**
     * Link equivalent of [withEventCopies].
     */
    private inline fun <R> withLinkCopies(
        block: (system: List<EmbraceLinkData>, custom: List<EmbraceLinkData>) -> R,
    ): R {
        val system: List<EmbraceLinkData>
        val custom: List<EmbraceLinkData>
        synchronized(collectionLock) {
            system = systemLinks?.toList().orEmpty()
            custom = customLinks?.toList().orEmpty()
        }
        return block(system, custom)
    }

    private fun redactCustomEvents(customEvents: List<SpanEvent>): List<SpanEvent> =
        customEvents.map {
            SpanEventImpl(
                name = it.name,
                timestampNanos = it.timestampNanos,
                attributes = it.attributes.redactIfSensitive(),
            )
        }

    private fun redactCustomLinks(customLinks: List<EmbraceLinkData>): List<EmbraceLinkData> =
        customLinks.map { it.copy(attributes = it.attributes.redactIfSensitive()) }

    private fun getAttributesPayload(): List<Attribute> {
        val attributes = systemAttributes.toEmbracePayload() + customAttributes.redactIfSensitive().toEmbracePayload()

        // the OTel span carries the number, which is not kept among this span's own attributes
        val stateNumber = stateStartNumber
        return if (stateNumber > 0) {
            attributes + Attribute(StateAttributes.SEQUENCE, stateNumber.toString())
        } else {
            attributes
        }
    }

    private fun canSnapshot(): Boolean = spanId != null && spanStartTimeMs > UNSET_TIME

    /**
     * Adds the event from [eventSupplier] to the system or custom event collection, unless the span is not
     * recording or that collection has reached [max]. Inlined so no closure is allocated on this hot path.
     */
    private inline fun recordEvent(system: Boolean, max: Int, eventSupplier: () -> SpanEvent?): Boolean {
        var added = false
        if (isRecording && eventCount(system) < max) {
            synchronized(collectionLock) {
                if (eventCount(system) < max && isRecording) {
                    eventSupplier()?.let { event ->
                        if (system) {
                            systemEvents().add(event)
                            systemEventCount++
                        } else {
                            customEvents().add(event)
                            customEventCount++
                        }
                        added = true
                    }
                }
            }
        }

        if (added) {
            notifyChanged()
            return true
        }

        deps.telemetryService.trackAppliedLimit(SPAN_EVENT_TELEMETRY_TYPE, AppliedLimitType.DROP)
        return false
    }

    /**
     * Link equivalent of [recordEvent].
     */
    private inline fun recordLink(system: Boolean, max: Int, linkSupplier: () -> EmbraceLinkData): Boolean {
        var added = false
        if (isRecording && linkCount(system) < max) {
            synchronized(collectionLock) {
                if (linkCount(system) < max && isRecording) {
                    val link = linkSupplier()
                    if (system) {
                        systemLinks().add(link)
                        systemLinkCount++
                    } else {
                        customLinks().add(link)
                        customLinkCount++
                    }
                    added = true
                }
            }
        }

        if (added) {
            notifyChanged()
            return true
        }

        deps.telemetryService.trackAppliedLimit(SPAN_LINK_TELEMETRY_TYPE, AppliedLimitType.DROP)
        return false
    }

    private fun eventCount(system: Boolean): Int = if (system) systemEventCount else customEventCount

    private fun linkCount(system: Boolean): Int = if (system) systemLinkCount else customLinkCount

    // the get-or-create accessors below must only be called while holding collectionLock
    private fun systemEvents(): MutableList<SpanEvent> =
        systemEvents ?: ArrayList<SpanEvent>(INITIAL_COLLECTION_CAPACITY).also { systemEvents = it }

    private fun customEvents(): MutableList<SpanEvent> =
        customEvents ?: ArrayList<SpanEvent>(INITIAL_COLLECTION_CAPACITY).also { customEvents = it }

    private fun systemLinks(): MutableList<EmbraceLinkData> =
        systemLinks ?: ArrayList<EmbraceLinkData>(INITIAL_COLLECTION_CAPACITY).also { systemLinks = it }

    private fun customLinks(): MutableList<EmbraceLinkData> =
        customLinks ?: ArrayList<EmbraceLinkData>(INITIAL_COLLECTION_CAPACITY).also { customLinks = it }

    private fun spanStarted() = startedSpan.get() != null

    /**
     * Whether this span's own data can still be changed: freely before it starts, and while it is
     * recording. A stopped span is immutable. Mirrors the condition [updateName] applies, and is
     * deliberately a lock-free read so callers holding another monitor never acquire [startedSpan].
     */
    private fun mutable() = !spanStarted() || isRecording

    /**
     * Tells the repository this span's data changed. Must be called after the monitor is released.
     */
    private fun notifyChanged() {
        deps.spanRepository.notifySpanChanged(this)
    }

    private fun Map<String, Any>.redactIfSensitive(): Map<String, Any> {
        return mapValues { redactIfSensitive(it.key, it.value) }
    }

    private fun redactIfSensitive(key: String, value: Any): Any {
        val redactionFunction = deps.redactionFunction ?: return value
        val payloadValue = value.toPayloadString() ?: return value
        val redacted = redactionFunction(key, payloadValue)
        return if (redacted == payloadValue) value else redacted
    }

    /**
     * Writes attributes to the OTel span as their payload string, so OTLP exporters receive
     * string values rather than the type they are stored as.
     */
    private fun AttributesMutator.setPayloadStringAttributes(attributes: Map<String, Any>) {
        attributes.forEach { (key, value) -> setStringAttribute(key, value.toPayloadString().orEmpty()) }
    }

    private fun populateAttributes(spanToStop: Span) {
        spanToStop.setPayloadStringAttributes(systemAttributes)
        spanToStop.setPayloadStringAttributes(customAttributes.redactIfSensitive())
    }

    private fun populateEvents(spanToStop: Span) {
        withEventCopies { system, custom ->
            (system + redactCustomEvents(custom)).forEach { event ->
                val eventAttributes = deps.dataValidator.truncateAttributes(event.attributes, internal)

                spanToStop.addEvent(
                    name = event.name,
                    timestamp = event.timestampNanos,
                ) {
                    setPayloadStringAttributes(eventAttributes)
                }
            }
        }
    }

    private fun populateLinks(spanToStop: Span) {
        withLinkCopies { system, custom ->
            (system + redactCustomLinks(custom)).forEach {
                val linkAttributes = deps.dataValidator.truncateAttributes(it.attributes, false)
                spanToStop.addLink(it.spanContext) {
                    setPayloadStringAttributes(linkAttributes)
                }
            }
        }
    }

    private inline fun <T> guard(default: T, action: () -> T): T =
        deps.errorHandler.guardSdkCode(SdkErrorType.SpanOperationFail, default, action)

    private fun validateName(name: String) =
        deps.dataValidator.truncateName(
            name = name,
            internal = internal,
        )
}
