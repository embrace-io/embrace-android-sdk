package io.embrace.android.embracesdk.benchmark.fakes

import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.context.TraceFlags
import io.embrace.android.embracesdk.context.TraceState
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.ErrorCode
import io.opentelemetry.kotlin.ExperimentalApi

/**
 * An [EmbraceSpan] that keeps what is done to it, timed by [clock] when it is given no time. Like the SDK's spans,
 * it starts and stops once, and takes attributes and events only while it is recording. It models what scenarios do
 * with a span, and anything else fails.
 */
@OptIn(ExperimentalApi::class)
internal class FakeEmbraceSpan(
    val name: String,
    override val parent: EmbraceSpan?,
    override val autoTerminationMode: AutoTerminationMode,
    private val clock: () -> Long,
) : EmbraceSpan {

    var startTimeMs: Long? = null
        private set

    var endTimeMs: Long? = null
        private set

    var errorCode: ErrorCode? = null
        private set

    val attributes: MutableMap<String, Any> = mutableMapOf()
    val events: MutableList<Event> = mutableListOf()

    override val spanContext: SpanContext = InvalidSpanContext

    override val isRecording: Boolean
        get() = startTimeMs != null && endTimeMs == null

    @Suppress("OVERRIDE_DEPRECATION")
    override fun start(startTimeMs: Long?): Boolean {
        if (this.startTimeMs != null) {
            return false
        }
        this.startTimeMs = startTimeMs ?: clock()
        return true
    }

    override fun end(errorCode: ErrorCode?, endTimeMs: Long?): Boolean {
        if (!isRecording) {
            return false
        }
        this.errorCode = errorCode
        this.endTimeMs = endTimeMs ?: clock()
        return true
    }

    override fun addEvent(name: String, timestampMs: Long?, attributes: Map<String, Any>): Boolean {
        if (!isRecording) {
            return false
        }
        events += Event(name, timestampMs ?: clock(), attributes)
        return true
    }

    override fun addAttribute(key: String, value: Any): Boolean {
        if (!isRecording) {
            return false
        }
        attributes[key] = value
        return true
    }

    override fun recordException(exception: Throwable, attributes: Map<String, Any>): Boolean =
        error("recordException")

    override fun updateName(newName: String): Boolean = error("updateName")

    override fun addLink(linkedSpanContext: SpanContext, attributes: Map<String, Any>): Boolean = error("addLink")

    data class Event(
        val name: String,
        val timestampMs: Long,
        val attributes: Map<String, Any>,
    )
}

private object InvalidSpanContext : SpanContext, TraceFlags, TraceState {
    override val traceId: String = "0".repeat(32)
    override val traceIdBytes: ByteArray get() = ByteArray(16)
    override val spanId: String = "0".repeat(16)
    override val spanIdBytes: ByteArray get() = ByteArray(8)
    override val traceFlags: TraceFlags get() = this
    override val isValid: Boolean = false
    override val isRemote: Boolean = false
    override val traceState: TraceState get() = this
    override val isSampled: Boolean = false
    override val isRandom: Boolean = false
    override fun get(key: String): String? = null
    override fun asMap(): Map<String, String> = emptyMap()
}
