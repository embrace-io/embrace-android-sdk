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
import io.embrace.android.embracesdk.internal.logging.guardUserCode
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.payload.toPayloadString
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.otel.sdk.setEmbraceAttribute
import io.embrace.android.embracesdk.internal.otel.sdk.setTypedAttribute
import io.embrace.android.embracesdk.internal.otel.sdk.setTypedAttributes
import io.embrace.android.embracesdk.internal.otel.sdk.toAttributeValue
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanProcessor.Companion.SPAN_PROCESSOR_ATTRIBUTE_COUNT
import io.embrace.android.embracesdk.internal.otel.toEmbracePayload
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Link
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.spans.SpanStartDsl
import io.opentelemetry.kotlin.Clock
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.SpanContext
import io.opentelemetry.kotlin.tracing.SpanCreationAction
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.SpanLinkCreator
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
) : EmbraceSpanFactory {

    private val deps = SpanDependencies(
        openTelemetryClock = openTelemetryClock,
        spanRepository = spanRepository,
        dataValidator = dataValidator,
        stopCallback = stopCallback,
        redactionFunction = redactionFunction,
        telemetryService = telemetryService,
        errorHandler = errorHandler,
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
) {
    /**
     * Runs [action], tracking a failure as an SDK error and counting it as a drop of [telemetryType].
     */
    inline fun dropOnFailure(telemetryType: String, action: () -> Unit) {
        val succeeded = errorHandler.guardSdkCode(SdkErrorType.SpanOperationFail, false) {
            action()
            true
        }
        if (!succeeded) {
            telemetryService.trackAppliedLimit(telemetryType, AppliedLimitType.Drop)
        }
    }

    /**
     * Sets each of [attributes] on [mutator], dropping one that fails, and returns how many were set.
     */
    fun setTypedAttributesOrDrop(mutator: AttributesMutator, attributes: Map<String, Any>): Int {
        var count = 0
        attributes.forEach { (key, value) ->
            dropOnFailure(SPAN_ATTRIBUTE_TELEMETRY_TYPE) {
                mutator.setTypedAttribute(key, value)
                count++
            }
        }
        return count
    }
}

private const val SPAN_ATTRIBUTE_TELEMETRY_TYPE = "span_attribute"

// the error code a span may be ended with is set on the OTel span apart from the SDK's other attributes
private const val ERROR_CODE_ATTRIBUTE_COUNT = 1
private const val SPAN_LINK_TELEMETRY_TYPE = "span_link"
private const val SPAN_EVENT_TELEMETRY_TYPE = "span_event"

/**
 * Sentinel for a start/end time that has not been recorded.
 */
private const val UNSET_TIME = 0L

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

    override val autoTerminationMode: AutoTerminationMode = otelSpanStartArgs.autoTerminationMode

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

    private var applyingStartAction: Boolean = false
    private var creationLinkCount: Int = 0
    private var creationAttributeKeys: Set<String> = emptySet()

    private val parentContext = otelSpanStartArgs.parentContext

    override val parent: EmbraceSpan? = parentContext.getEmbraceSpan()

    @Volatile
    override var spanContext: io.embrace.android.embracesdk.context.SpanContext = invalidEmbraceSpanContext
        private set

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

        val creationAction = startArgs?.startAction?.let(::applyStartAction)

        synchronized(startedSpan) {
            val args = startArgs ?: return@guard false
            val newSpan = args.startSpan(attemptedStartTimeMs, creationAction)
            if (newSpan.isRecording()) {
                startedSpan.set(newSpan)
                spanContext = newSpan.spanContext.toEmbraceSpanContext()
                startArgs = null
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

    override fun end(errorCode: ErrorCode?, endTimeMs: Long?): Boolean =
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
                deps.stopCallback?.invoke(spanId)
                val errorCodeSet = errorCode != null || status is StatusData.Error
                if (errorCode != null) {
                    setSpanStatus(ERROR_STATUS)
                    spanToStop.setEmbraceAttribute(errorCode)
                } else if (status is StatusData.Error) {
                    spanToStop.setEmbraceAttribute(ErrorCodeAttribute.Failure)
                }

                populateAttributes(spanToStop, errorCodeSet)
                populateEvents(spanToStop)
                populateLinks(spanToStop)

                spanToStop.end(attemptedEndTimeMs.millisToNanos())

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
     * Once a span has stopped it has been exported to an independent [Span] payload, so its own
     * event/link collections are redundant. Drop the references to allow GC on the collections during
     * the remainder of the session part.
     */
    private fun releaseRetainedData() {
        synchronized(collectionLock) {
            systemEvents = null
            customEvents = null
            systemLinks = null
            customLinks = null
        }
    }

    override fun addEvent(name: String, timestampMs: Long?, attributes: Map<String, Any>): Boolean = guard(false) {
        recordEvent(
            system = false,
            max = deps.dataValidator.maxCustomEventCount(),
        ) {
            deps.dataValidator.createTruncatedSpanEvent(
                name = name,
                timestampMs = timestampMs?.normalizeTimestampAsMillis() ?: deps.openTelemetryClock.now().nanosToMillis(),
                internal = internal,
                attributes = attributes,
            )
        }
    }

    override fun recordException(exception: Throwable, attributes: Map<String, Any>): Boolean = guard(false) {
        recordEvent(
            system = false,
            max = deps.dataValidator.maxCustomEventCount(),
        ) {
            deps.dataValidator.createTruncatedSpanEvent(
                name = deps.dataValidator.otelLimitsConfig.getExceptionEventName(),
                timestampMs = deps.openTelemetryClock.now().nanosToMillis(),
                internal = internal,
                attributes = attributes,
                sdkAttributes = exception.toExceptionEventAttributes(emptyMap()),
            )
        }
    }

    override fun addSystemEvent(name: String, timestampMs: Long?, attributes: Map<String, Any>?): Boolean =
        recordEvent(
            system = true,
            max = deps.dataValidator.maxSystemEventCount(),
        ) {
            deps.dataValidator.createTruncatedSpanEvent(
                name = name,
                timestampMs = timestampMs?.normalizeTimestampAsMillis() ?: deps.openTelemetryClock.now().nanosToMillis(),
                internal = internal,
                attributes = attributes ?: emptyMap(),
                maxAttributeCount = deps.dataValidator.otelLimitsConfig.getMaxSystemEventAttributeCount(),
            )
        }

    override fun getStartTimeMs(): Long? = spanStartTimeMs.takeIf { it > UNSET_TIME }

    override fun setAttribute(key: String, value: Any): Boolean = guard(false) {
        // Reserved attribute that can't be set by customers.
        // In the future, this should be expanded to more reserved attributes.
        if (key == EmbCommonAttributes.EMB_EXPERIMENTS) {
            return@guard false
        }

        if (key.isNotBlank() && deps.dataValidator.hasCapacityForCustomAttribute(customAttributes, key, internal)) {
            var added = false
            var changed = false
            synchronized(customAttributes) {
                if (deps.dataValidator.hasCapacityForCustomAttribute(customAttributes, key, internal) && canAddCustomData()) {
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
                if (changed && !applyingStartAction) {
                    notifyChanged()
                }
                return@guard true
            }
        }

        deps.telemetryService.trackAppliedLimit(SPAN_ATTRIBUTE_TELEMETRY_TYPE, AppliedLimitType.Drop)
        false
    }

    override fun setName(name: String): Boolean = guard(false) {
        if (name.isNotBlank()) {
            var updated = false
            synchronized(startedSpan) {
                if (!spanStarted() || isRecording) {
                    spanName = name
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
        recordLink(system = true, max = deps.dataValidator.maxSystemLinkCount()) {
            // built in place to avoid the vararg array and Pair that mutableMapOf(type.key to type.value) allocates
            val attrs = buildMap(attributes.size + 1) {
                put(type.key, type.value)
                putAll(attributes)
            }
            EmbraceLinkData(linkedSpanContext, attrs)
        }

    override fun addLink(
        linkedSpanContext: io.embrace.android.embracesdk.context.SpanContext,
        attributes: Map<String, Any>,
    ): Boolean = guard(false) {
        val context = linkedSpanContext.resolveSpanContext() ?: return@guard false
        addLink(context.toOtelSpanContext(), attributes)
    }

    override fun addLink(linkedSpanContext: SpanContext, attributes: Map<String, Any>): Boolean = guard(false) {
        if (!linkedSpanContext.isValid && attributes.isEmpty() && linkedSpanContext.traceState.asMap().isEmpty()) {
            return@guard false
        }
        recordLink(system = false, max = deps.dataValidator.maxCustomLinkCount()) {
            EmbraceLinkData(linkedSpanContext, deps.dataValidator.truncateAttributes(attributes, false))
        }
    }

    override fun asNewContext(): Context? = startedSpan.get()?.run {
        return Span.storeInContext(parentContext, this)
    }

    override fun asW3cTraceParent(): String? = startedSpan.get()?.spanContext?.run { "00-$traceId-$spanId-01" }

    override fun snapshot(): io.embrace.android.embracesdk.internal.payload.Span? {
        return if (canSnapshot()) {
            io.embrace.android.embracesdk.internal.payload.Span(
                traceId = traceId,
                spanId = spanId,
                parentSpanId = parent?.spanContext?.takeIf { it.isValid }?.spanId
                    ?: SpanContext.fromContext(parentContext).takeIf { it.isValid }?.spanId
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

    override fun addSdkAttribute(key: String, value: Any): Unit = guard(Unit) {
        val (truncatedKey, truncatedValue) = deps.dataValidator.truncateAttribute(key, value, internal = true)
        // redacted as the app's attributes are, as these were before they moved to the SDK's allowance
        addSystemAttribute(truncatedKey, redactIfSensitive(truncatedKey, truncatedValue))
    }

    override fun addSystemAttribute(key: String, value: Any) {
        val max = deps.dataValidator.maxSystemAttributeCount()
        val retained = deps.errorHandler.guardSdkCode(SdkErrorType.SpanOperationFail, null) { value.toAttributeValue() }
        if (retained != null && (systemAttributes.containsKey(key) || systemAttributes.size < max)) {
            var written = false
            var changed = false
            synchronized(systemAttributes) {
                if ((systemAttributes.containsKey(key) || systemAttributes.size < max) && mutable()) {
                    changed = systemAttributes.put(key, retained) != retained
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
        deps.telemetryService.trackAppliedLimit(SPAN_ATTRIBUTE_TELEMETRY_TYPE, AppliedLimitType.Drop)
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

    private fun getAttributesPayload(): List<Attribute> =
        systemAttributes.toEmbracePayload() + customAttributes.redactIfSensitive().toEmbracePayload()

    private fun canSnapshot(): Boolean = spanStarted() && spanStartTimeMs > UNSET_TIME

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

        deps.telemetryService.trackAppliedLimit(SPAN_EVENT_TELEMETRY_TYPE, AppliedLimitType.Drop)
        return false
    }

    /**
     * Link equivalent of [recordEvent].
     */
    private inline fun recordLink(system: Boolean, max: Int, linkSupplier: () -> EmbraceLinkData): Boolean {
        var added = false
        if (canAddCustomData() && linkCount(system) < max) {
            synchronized(collectionLock) {
                if (linkCount(system) < max && canAddCustomData()) {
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
            if (!applyingStartAction) {
                notifyChanged()
            }
            return true
        }

        deps.telemetryService.trackAppliedLimit(SPAN_LINK_TELEMETRY_TYPE, AppliedLimitType.Drop)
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
     * recording. A stopped span is immutable. Mirrors the condition [setName] applies, and is
     * deliberately a lock-free read so callers holding another monitor never acquire [startedSpan].
     */
    private fun mutable() = !spanStarted() || isRecording

    private fun canAddCustomData() = isRecording || applyingStartAction

    /**
     * Runs [action] before the OTel span starts and returns what must be passed at its creation so samplers can see it.
     * If [action] throws, what it set before throwing is kept, as for every other span path.
     */
    private fun applyStartAction(action: SpanStartDsl.() -> Unit): (SpanCreationAction.() -> Unit)? {
        applyingStartAction = true
        guard(Unit) {
            deps.errorHandler.guardUserCode { SpanStartDslAdapter(this).action() }
        }
        applyingStartAction = false
        val attributes = customAttributes.redactIfSensitive()
        creationAttributeKeys = attributes.keys
        val links = withLinkCopies { _, custom -> redactCustomLinks(custom) }
        if (attributes.isEmpty() && links.isEmpty()) {
            return null
        }
        creationLinkCount = links.size
        return {
            setTypedAttributes(attributes)
            addLinks(links, redact = false)
        }
    }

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

    // The populate functions below run app objects' toString() while holding the span's monitor. Each attribute, event
    // and link is guarded separately so a value that throws is dropped rather than preventing the OTel span ending.
    private fun populateAttributes(spanToStop: Span, errorCodeSet: Boolean) {
        val systemCount = deps.setTypedAttributesOrDrop(spanToStop, systemAttributes)
        // the span processor and the error code are set outside these maps, so leave room for them under
        // OpenTelemetry's limit: past it OpenTelemetry would drop attributes without telling anyone. The app's
        // attributes the span was created with already hold their room.
        // where the room cannot be worked out, only the attributes the span was created with are kept
        var room = deps.errorHandler.guardSdkCode(SdkErrorType.SpanOperationFail, 0) {
            if (deps.dataValidator.limitsApply()) {
                deps.dataValidator.maxTotalAttributeCount() - SPAN_PROCESSOR_ATTRIBUTE_COUNT -
                    (if (errorCodeSet) ERROR_CODE_ATTRIBUTE_COUNT else 0) - systemCount -
                    creationAttributeKeys.size
            } else {
                Int.MAX_VALUE
            }
        }
        var dropped = 0
        customAttributes.forEach { (key, value) ->
            if (key !in creationAttributeKeys && room-- <= 0) {
                dropped++
                return@forEach
            }
            deps.dropOnFailure(SPAN_ATTRIBUTE_TELEMETRY_TYPE) {
                spanToStop.setTypedAttribute(key, redactIfSensitive(key, value))
            }
        }
        deps.errorHandler.guardSdkCode(SdkErrorType.SpanOperationFail) {
            repeat(dropped) {
                deps.telemetryService.trackAppliedLimit(SPAN_ATTRIBUTE_TELEMETRY_TYPE, AppliedLimitType.Drop)
            }
        }
    }

    private fun populateEvents(spanToStop: Span) {
        withEventCopies { system, custom ->
            system.forEach { spanToStop.addEventOrDrop(it, redact = false) }
            custom.forEach { spanToStop.addEventOrDrop(it, redact = true) }
        }
    }

    private fun Span.addEventOrDrop(event: SpanEvent, redact: Boolean) = deps.dropOnFailure(SPAN_EVENT_TELEMETRY_TYPE) {
        val attributes = if (redact) event.attributes.redactIfSensitive() else event.attributes
        val eventAttributes = deps.dataValidator.truncateAttributes(attributes, internal)
        addEvent(name = event.name, timestamp = event.timestampNanos) {
            deps.setTypedAttributesOrDrop(this, eventAttributes)
        }
    }

    private fun populateLinks(spanToStop: Span) {
        withLinkCopies { system, custom ->
            spanToStop.addLinks(system, redact = false)
            spanToStop.addLinks(custom.drop(creationLinkCount), redact = true)
        }
    }

    private fun SpanLinkCreator.addLinks(links: List<EmbraceLinkData>, redact: Boolean) {
        links.forEach { link ->
            deps.dropOnFailure(SPAN_LINK_TELEMETRY_TYPE) {
                val attributes = if (redact) link.attributes.redactIfSensitive() else link.attributes
                val linkAttributes = deps.dataValidator.truncateAttributes(attributes, false)
                addLink(link.spanContext) {
                    deps.setTypedAttributesOrDrop(this, linkAttributes)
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

private class SpanStartDslAdapter(private val span: EmbraceSpan) : SpanStartDsl {
    override fun setAttribute(key: String, value: Any): Boolean = span.setAttribute(key, value)

    override fun addLink(
        linkedSpanContext: io.embrace.android.embracesdk.context.SpanContext,
        attributes: Map<String, Any>,
    ): Boolean =
        span.addLink(linkedSpanContext, attributes)
}
