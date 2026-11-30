package io.embrace.android.embracesdk.testcases.features.appstate

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.aliases.OtelJavaLogRecordData
import io.opentelemetry.kotlin.aliases.OtelJavaSpanData
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assume.assumeTrue
import java.util.concurrent.ConcurrentHashMap

/**
 * Remote config that turns on state recording by the recorder, with the switches it depends on.
 */
internal fun recordedStateConfig(base: RemoteConfig = RemoteConfig()): RemoteConfig = base.copy(
    pctStateCaptureEnabledV2 = 100f,
    pctStateV2Enabled = 100f,
    pctMultiFilePersistenceEnabled = 100f,
)

/**
 * Recorder-based state capture is only supported on the Kotlin OpenTelemetry implementation.
 */
internal fun assumeRecordedState(mode: OtelSdkMode) {
    assumeTrue("state is recorded only on the Kotlin implementation", mode == OtelSdkMode.REGULAR)
}

internal fun Envelope<SessionPartPayload>.changeLog(): Span =
    checkNotNull(data.spans?.singleOrNull { it.name == AppStateKeys.CHANGE_LOG_SPAN }) { "no change log in the part" }

internal fun Envelope<SessionPartPayload>.changeLogOrNull(): Span? =
    data.spans?.singleOrNull { it.name == AppStateKeys.CHANGE_LOG_SPAN }

internal fun List<Attribute>?.value(key: String): String? = this?.singleOrNull { it.key == key }?.data

/**
 * How many times the SDK counted [type] among what it refused or left out, as the session part that ended next carries it.
 */
internal fun Envelope<SessionPartPayload>.sdkCount(type: String): Int =
    findSessionPartSpan().attributes.value("emb.private.applied_limit.$type.drop")?.toInt() ?: 0

/**
 * The arguments the SDK built [source] with, so that a test can make another data source that shares its event bus, clock
 * and telemetry.
 */
internal fun StateDataSource<*>.instrumentationArgs(): InstrumentationArgs =
    StateDataSource::class.java.getDeclaredField("args").apply { isAccessible = true }.get(this) as InstrumentationArgs

internal fun Span.attr(key: String): String? = attributes.value(key)

internal fun Log.attr(key: String): String? = attributes.value(key)

/**
 * One change as the change log lists it.
 */
internal data class ListedChange(val seq: Long, val name: String, val value: String, val generated: Boolean, val timeNanos: Long)

internal fun Span.listedChanges(): List<ListedChange> = events.orEmpty().map { event ->
    ListedChange(
        seq = checkNotNull(event.attributes.value(AppStateKeys.SEQ)).toLong(),
        name = checkNotNull(event.name).removePrefix(AppStateKeys.CHANGE_LOG_EVENT_PREFIX),
        value = checkNotNull(event.attributes.value(AppStateKeys.NEW_VALUE)),
        generated = event.attributes.value(AppStateKeys.NEW_VALUE_TYPE) == AppStateKeys.SYSTEM,
        timeNanos = checkNotNull(event.timestampNanos),
    )
}

/**
 * Every state's value at [seq], worked out from the change log's opening values and its changes up to that number.
 */
internal fun Span.valuesAt(seq: Long): Map<String, String> {
    val values = LinkedHashMap<String, String>()
    attributes.orEmpty().forEach {
        if (it.key?.startsWith(AppStateKeys.INITIAL_VALUE) == true) {
            values[checkNotNull(it.key).removePrefix(AppStateKeys.INITIAL_VALUE)] = checkNotNull(it.data)
        }
    }
    listedChanges().filter { it.seq <= seq }.forEach { values[it.name] = it.value }
    return values
}

/**
 * The values a packed stamp holds, by state, with whether each was generated.
 */
internal fun unpack(packed: String): Map<String, Pair<String, Boolean>> {
    val result = LinkedHashMap<String, Pair<String, Boolean>>()
    var i = 0
    val sb = StringBuilder()
    var name: String? = null
    var generated = false
    fun flush() {
        name?.let { result[it] = sb.toString() to generated }
        sb.clear()
        name = null
    }
    while (i < packed.length) {
        val c = packed[i]
        when {
            c == '\\' && i + 1 < packed.length -> {
                sb.append(packed[i + 1])
                i++
            }
            (c == '=' || c == '~') && name == null -> {
                name = sb.toString()
                generated = c == '~'
                sb.clear()
            }
            c == ';' -> flush()
            else -> sb.append(c)
        }
        i++
    }
    flush()
    return result
}

/**
 * A test harness whose log batching runs inline, so that logs are delivered without waiting on a real worker. Workers in
 * [alsoFaked] are faked too, and left to the test to run.
 */
internal fun appStateSetup(
    alsoFaked: List<Worker.Background> = emptyList(),
    simulatedSdkInt: Int? = null,
): EmbraceSetupInterface =
    EmbraceSetupInterface(
        workersToFake = listOf(Worker.Background.NonIoRegWorker) + alsoFaked,
        simulatedSdkInt = simulatedSdkInt,
    ).apply {
        getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
    }

/**
 * Attributes of what an app's own exporters receive.
 */
internal fun OtelJavaLogRecordData.str(key: String): String? = attributes.get(AttributeKey.stringKey(key))

internal fun OtelJavaLogRecordData.num(key: String): Long? = attributes.get(AttributeKey.longKey(key))

internal fun OtelJavaLogRecordData.keys(): Set<String> = attributes.asMap().keys.map { it.key }.toSet()

internal fun OtelJavaSpanData.str(key: String): String? = attributes.get(AttributeKey.stringKey(key))

internal fun OtelJavaSpanData.num(key: String): Long? = attributes.get(AttributeKey.longKey(key))

internal fun OtelJavaSpanData.keys(): Set<String> = attributes.asMap().keys.map { it.key }.toSet()

internal fun OtelJavaLogRecordData.isStateEvent(name: String): Boolean = eventName == name

internal fun OtelJavaLogRecordData.isAnyStateEvent(): Boolean =
    eventName == AppStateKeys.CHANGE_EVENT || eventName == AppStateKeys.SNAPSHOT_EVENT

/**
 * Whether [key] is one the SDK sets to describe state, in the old per-state form or the new one.
 */
internal fun isStateAttribute(key: String): Boolean =
    key.startsWith(AppStateKeys.STEM) || key.startsWith(AppStateKeys.V1_STEM)

internal fun List<Attribute>?.keys(): Set<String> = orEmpty().mapNotNull { it.key }.toSet()

/**
 * An app's span processor that notes the attributes it is shown, by span name, when a span starts, is ending and has ended,
 * and writes [writeOnEnding] onto each span that is ending.
 */
internal class ObservingSpanProcessor(private val writeOnEnding: Map<String, String> = emptyMap()) : SpanProcessor {

    val atStart = ConcurrentHashMap<String, Map<String, Any>>()
    val atEnding = ConcurrentHashMap<String, Map<String, Any>>()
    val atEnd = ConcurrentHashMap<String, Map<String, Any>>()

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        atStart[span.name] = span.attributes.toMap()
    }

    override fun onEnding(span: ReadWriteSpan) {
        atEnding[span.name] = span.attributes.toMap()
        writeOnEnding.forEach { (key, value) -> span.setStringAttribute(key, value) }
    }

    override fun onEnd(span: ReadableSpan) {
        atEnd[span.name] = span.attributes.toMap()
    }

    override fun isStartRequired(): Boolean = true

    override fun isEndRequired(): Boolean = true

    override fun isOnEndingRequired(): Boolean = true

    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}

/**
 * Test span processor: remembers the span object from each onStart call, keyed by span name, and when [writeUnderStem]
 * is set tries to write state-prefixed keys through every setter during onStart and onEnding.
 */
internal class KeepingSpanProcessor(private val writeUnderStem: Boolean = false) : SpanProcessor {

    val keptFromStart = ConcurrentHashMap<String, ReadWriteSpan>()

    override fun onStart(span: ReadWriteSpan, parentContext: Context) {
        keptFromStart[span.name] = span
        if (writeUnderStem) {
            span.writeThroughEverySetter(AppStateKeys.SEQ, "start")
        }
    }

    override fun onEnding(span: ReadWriteSpan) {
        if (writeUnderStem) {
            span.writeThroughEverySetter(AppStateKeys.SEQ, "ending")
            span.writeThroughEverySetter(AppStateKeys.END_SEQ, "ending")
        }
    }

    override fun onEnd(span: ReadableSpan) {
    }

    override fun isStartRequired(): Boolean = true

    override fun isEndRequired(): Boolean = true

    override fun isOnEndingRequired(): Boolean = true

    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}

/**
 * The keys [writeThroughEverySetter] writes besides [key] itself, one for each setter, for a write made at [phase].
 */
internal fun stemKeysWritten(phase: String): List<String> =
    (0 until SETTER_COUNT).map { "${AppStateKeys.STEM}custom.$phase.$it" } + AppStateKeys.STEM_ALONE

private const val SETTER_COUNT = 10

/**
 * Calls each of the ten AttributesMutator setters twice, once for [key] and once for a distinct state-prefixed key, then
 * writes the bare prefix.
 */
private fun AttributesMutator.writeThroughEverySetter(key: String, phase: String) {
    val own = stemKeysWritten(phase)
    val writes: List<(String) -> Unit> = listOf(
        { setStringAttribute(it, "999") },
        { setBooleanAttribute(it, true) },
        { setLongAttribute(it, 999L) },
        { setDoubleAttribute(it, 999.0) },
        { setStringListAttribute(it, listOf("999")) },
        { setBooleanListAttribute(it, listOf(true)) },
        { setLongListAttribute(it, listOf(999L)) },
        { setDoubleListAttribute(it, listOf(999.0)) },
        { setByteArrayAttribute(it, byteArrayOf(9)) },
        { setAnyValueAttribute(it, AnyValue.LongValue(999L)) },
    )
    writes.forEachIndexed { i, write ->
        write(key)
        write(own[i])
    }
    setStringAttribute(AppStateKeys.STEM_ALONE, "999")
}
