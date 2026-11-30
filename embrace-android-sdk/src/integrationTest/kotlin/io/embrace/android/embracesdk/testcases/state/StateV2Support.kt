package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * Remote config under which the newer state model runs, given the Kotlin OpenTelemetry SDK. [pctStateV2] is its own switch.
 */
internal fun stateV2RemoteConfig(pctStateV2: Float? = 100f, multiFile: Boolean = true): RemoteConfig = RemoteConfig(
    pctStateCaptureEnabledV2 = 100f,
    pctStateV2Enabled = pctStateV2,
    pctMultiFilePersistenceEnabled = if (multiFile) 100f else 0f,
)

internal val STATE_V2_WORKERS = listOf(
    Worker.Background.SessionPersistenceWorker,
    Worker.Background.NonIoRegWorker,
    Worker.Background.IoRegWorker,
    Worker.Background.StateEventWorker,
)

/**
 * A setup in which everything state capture hands to a worker runs inline, so a test sees its effect straight away.
 */
internal fun stateV2Setup(): EmbraceSetupInterface = EmbraceSetupInterface(workersToFake = STATE_V2_WORKERS).apply {
    STATE_V2_WORKERS.forEach { getFakedWorkerExecutor(it).blockingMode = false }
}

/**
 * Current sequence number of the running SDK's recorder.
 */
internal fun SdkIntegrationTestRule.stateSequence(): Long =
    checkNotNull(services.otelSdkConfig.stateAssociation).snapshots.current().sequence

/**
 * The folders of the session parts that are on the device and not yet delivered, oldest first.
 */
internal fun SdkIntegrationTestRule.sessionPartDirs(): List<File> {
    val storage = testSdkStorage(services.appContext)
    return storage.dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile().listFiles().orEmpty().sortedBy { it.name }
}

/**
 * An SDK-generated value whose text is indistinguishable from an app-supplied one.
 */
internal data class MadeUpValue(val text: String) : SystemStateValue {
    override fun toString(): String = text
}

/**
 * Reports [value] for the test state at the current time.
 */
internal fun EmbraceActionInterface.reportTestState(value: Any, droppedChanges: Int = 0, timeMs: Long = clock.now()) {
    findDataSource<TestStateDataSource>().onStateChange(value, timeMs, droppedTransitions = droppedChanges)
}

/**
 * Has an app put a value of its own under the key the SDK uses for when a log was handled, once on a log nobody gave a time
 * and once on a log the app gave a time, and checks what is stored and what the app's own exporter is handed. [alsoAssert] is
 * given the stored copy of the first of the two logs.
 */
internal fun SdkIntegrationTestRule.assertAppValueUnderLoggedAtKeyIsNotStored(
    config: RemoteConfig,
    logExporter: FakeLogRecordExporter,
    alsoAssert: (Log) -> Unit,
) {
    val loggedAt = "emb.observed_time_unix_nano"
    var handledAt = 0L
    runTest(
        persistedRemoteConfig = config,
        preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
        testCaseAction = {
            recordSession {
                embrace.logMessage("nobody gave a time", Severity.INFO, mapOf(loggedAt to "from the app", "kept" to "yes"))
                clock.tick(3_000)
                handledAt = clock.now()
                services.otelSdkWrapper.sdkLogger.emit(
                    body = "the app gave a time",
                    timestamp = (handledAt - 2_000) * 1_000_000,
                ) {
                    setStringAttribute(loggedAt, "from the app")
                }
            }
        },
        assertAction = {
            val logs = getSingleLogEnvelope().getLogs { true }
            val untimed = logs.single { it.body == "nobody gave a time" }
            assertTrue(untimed.attributes.orEmpty().none { it.key == loggedAt })
            assertEquals("yes", untimed.attr("kept"))
            alsoAssert(untimed)

            // where the SDK has a reading of its own to store, that is the only value under the key
            val timed = logs.single { it.body == "the app gave a time" }
            val stored = timed.attributes.orEmpty().filter { it.key == loggedAt }.map { it.data }
            assertEquals(listOf((handledAt * 1_000_000).toString()), stored)

            // the app's own exporter sees its value untouched
            listOf("nobody gave a time", "the app gave a time").forEach { body ->
                assertEquals("from the app", logExporter.exportedLogs.single { it.body == body }.attributes[loggedAt])
            }
        },
    )
}

internal fun Envelope<SessionPartPayload>.changeLogOrNull(): Span? = data.spans?.singleOrNull { it.name == "emb-states" }

internal fun Envelope<SessionPartPayload>.changeLog(): Span = checkNotNull(changeLogOrNull()) { "no change log in the part" }

internal fun Span.attr(key: String): String? = attributes?.singleOrNull { it.key == key }?.data

internal fun SpanEvent.attr(key: String): String? = attributes?.singleOrNull { it.key == key }?.data

internal fun Log.attr(key: String): String? = attributes?.singleOrNull { it.key == key }?.data

/**
 * Keys and values of everything on the span under the stem reserved for app state.
 */
internal fun Span.stateAttributes(): Map<String, String> =
    attributes.orEmpty().filter { it.key?.startsWith("emb.app.state.") == true }.associate { it.key!! to it.data!! }

/**
 * Extracts the state name from a change list event.
 */
internal fun SpanEvent.stateName(): String = checkNotNull(name).removePrefix("emb-state-")

internal fun SpanEvent.sequence(): Long = checkNotNull(attr("emb.app.state.seq")).toLong()

/**
 * Every state's value at [sequence], worked out from this change log alone: its opening values with each listed change up to
 * that number applied.
 */
internal fun Span.valuesAt(sequence: Long): Map<String, String> {
    val values = LinkedHashMap<String, String>()
    val prefix = "emb.app.state.initial_value."
    attributes.orEmpty().forEach { attribute ->
        val key = attribute.key.orEmpty()
        if (key.startsWith(prefix)) {
            values[key.removePrefix(prefix)] = attribute.data.orEmpty()
        }
    }
    events.orEmpty().forEach { event ->
        if (event.sequence() <= sequence) {
            values[event.stateName()] = event.attr("emb.app.state.new_value").orEmpty()
        }
    }
    return values
}

/**
 * Unpacks the packed form of a stamp into each state's value, undoing its escaping. A generated value keeps its `~` in front.
 */
internal fun unpackStates(packed: String): Map<String, String> {
    val values = LinkedHashMap<String, String>()
    val name = StringBuilder()
    val value = StringBuilder()
    var inValue = false
    var generated = false
    var i = 0
    fun flush() {
        values[name.toString()] = (if (generated) "~" else "") + value.toString()
        name.clear()
        value.clear()
        inValue = false
        generated = false
    }
    while (i < packed.length) {
        val c = packed[i]
        when {
            c == '\\' && i + 1 < packed.length -> {
                i++
                (if (inValue) value else name).append(packed[i])
            }
            !inValue && (c == '=' || c == '~') -> {
                inValue = true
                generated = c == '~'
            }
            c == ';' -> flush()
            else -> (if (inValue) value else name).append(c)
        }
        i++
    }
    if (packed.isNotEmpty()) {
        flush()
    }
    return values
}
