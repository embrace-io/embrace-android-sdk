package io.embrace.android.embracesdk.testcases.features

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceOtelExportAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePreSdkStartInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import java.io.File

internal const val CHANGE_LOG_NAME = "emb-states"
internal const val STATE_STEM = "emb.app.state."
internal const val SEQ = "emb.app.state.seq"
internal const val END_SEQ = "emb.app.state.end_seq"
internal const val PACKED = "emb.app.state.packed"
internal const val NEW_VALUE = "emb.app.state.new_value"
internal const val INITIAL_SEQ = "emb.app.state.initial_seq"
internal const val INITIAL_VALUE = "emb.app.state.initial_value."
internal const val NOT_IN_SESSION_COUNT = "emb.app.state.not_in_session_count."
internal const val TRUNCATED = "emb.app.state.truncated"
internal const val CHANGE_EVENT_PREFIX = "emb-state-"

/**
 * The name of the state that the test instrumentation defines.
 */
internal const val TEST_STATE = "test"

/**
 * Remote config with state journaling switched on or off. Journaling needs session parts persisted as multiple files.
 */
internal fun appStateConfig(
    journaling: Boolean = true,
    multiFile: Boolean = true,
    backgroundActivity: Boolean = true,
    stateCapture: Float? = null,
): RemoteConfig = RemoteConfig(
    pctAppStateEnabled = if (journaling) 100f else null,
    pctMultiFilePersistenceEnabled = if (multiFile) 100f else 0f,
    pctStateCaptureEnabledV2 = stateCapture,
    backgroundActivityConfig = BackgroundActivityRemoteConfig(if (backgroundActivity) 100f else 0f),
)

/**
 * Every worker a state change passes through runs its work inline, so that a test sees what was written and emitted as
 * soon as the change is reported, unless the test holds a worker back.
 */
internal fun appStateSetup(): EmbraceSetupInterface = EmbraceSetupInterface(workersToFake = APP_STATE_WORKERS).apply {
    APP_STATE_WORKERS.forEach { getFakedWorkerExecutor(it).blockingMode = false }
}

internal val APP_STATE_WORKERS = listOf(
    Worker.Background.SessionPersistenceWorker,
    Worker.Background.NonIoRegWorker,
    Worker.Background.IoRegWorker,
    Worker.Background.StateEventWorker,
)

internal fun List<Attribute>?.value(key: String): String? = this?.singleOrNull { it.key == key }?.data

internal fun Span.attr(key: String): String? = attributes.value(key)

internal fun SpanEvent.attr(key: String): String? = attributes.value(key)

internal fun Log.attr(key: String): String? = attributes.value(key)

internal fun Envelope<SessionPartPayload>.changeLogs(): List<Span> = findSpansByName(CHANGE_LOG_NAME)

internal fun Envelope<SessionPartPayload>.changeLog(): Span = changeLogs().single()

/**
 * The events of a change log that are changes of [state], or of every state.
 */
internal fun Span.changes(state: String? = null): List<SpanEvent> =
    events.orEmpty().filter { state == null || it.name == CHANGE_EVENT_PREFIX + state }

internal fun SpanEvent.seq(): Long = checkNotNull(attr(SEQ)).toLong()

internal fun SpanEvent.stateName(): String = checkNotNull(name).removePrefix(CHANGE_EVENT_PREFIX)

internal fun SpanEvent.timeMs(): Long = checkNotNull(timestampNanos).nanosToMillis()

/**
 * The change of [state] to [value] that a change log lists.
 */
internal fun Span.changeTo(state: String, value: String): SpanEvent = changes(state).single { it.attr(NEW_VALUE) == value }

/**
 * Every state's value at the number [seq], worked out from this change log alone: the values it opens with, with each
 * change it lists up to that number applied.
 */
internal fun Span.valuesAt(seq: Long): Map<String, String> {
    val values = LinkedHashMap<String, String>()
    attributes.orEmpty().forEach { attribute ->
        val key = checkNotNull(attribute.key)
        if (key.startsWith(INITIAL_VALUE)) {
            values[key.removePrefix(INITIAL_VALUE)] = checkNotNull(attribute.data)
        }
    }
    changes().filter { it.seq() <= seq }.forEach { values[it.stateName()] = checkNotNull(it.attr(NEW_VALUE)) }
    return values
}

/**
 * The values a packed stamp holds, by state. A generated value's mark is dropped.
 */
internal fun unpack(packed: String): Map<String, String> {
    val values = LinkedHashMap<String, String>()
    val name = StringBuilder()
    val value = StringBuilder()
    var inValue = false
    var escaped = false
    for (char in packed) {
        val target = if (inValue) value else name
        when {
            escaped -> {
                target.append(char)
                escaped = false
            }
            char == '\\' -> escaped = true
            !inValue && (char == '=' || char == '~') -> inValue = true
            char == ';' -> {
                values[name.toString()] = value.toString()
                name.setLength(0)
                value.setLength(0)
                inValue = false
            }
            else -> target.append(char)
        }
    }
    if (name.isNotEmpty()) {
        values[name.toString()] = value.toString()
    }
    return values
}

/**
 * Every attribute key a session part's payload carries, on its spans, their events and its span snapshots.
 */
internal fun Envelope<SessionPartPayload>.allAttributeKeys(): List<String> =
    (data.spans.orEmpty() + data.spanSnapshots.orEmpty()).flatMap { span ->
        span.attributes.orEmpty().mapNotNull(Attribute::key) +
            span.events.orEmpty().flatMap { it.attributes.orEmpty().mapNotNull(Attribute::key) }
    }

/**
 * Every state journal on the device, across the session parts still held there.
 */
internal fun stateJournalFiles(): List<File> =
    testSdkStorage(ApplicationProvider.getApplicationContext<Context>())
        .dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS)
        .toFile()
        .walkTopDown()
        .filter { it.name == "state_journal.pb" }
        .toList()

/**
 * Kills the process: every write still waiting on its worker dies with it.
 */
internal fun SdkIntegrationTestRule.killProcess() {
    setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).apply {
        blockingMode = true
        shutdownNow()
    }
    services.intakeService.shutdown()
}

/**
 * Starts the next process on the files the last one left on the device, and runs [assertAction] against what it delivers.
 */
internal fun SdkIntegrationTestRule.relaunch(
    instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
    remoteConfig: RemoteConfig = appStateConfig(),
    setupAction: EmbraceSetupInterface.() -> Unit = {},
    preSdkStartAction: EmbracePreSdkStartInterface.() -> Unit = {},
    testCaseAction: EmbraceActionInterface.() -> Unit = {},
    assertAction: EmbracePayloadAssertionInterface.() -> Unit = {},
    otelExportAssertion: EmbraceOtelExportAssertionInterface.() -> Unit = {},
) {
    services.networkConnectivityService.close()
    services.otelSdkConfig.close()
    services.workerThreadPool.close()

    // the config the last process cached would otherwise be read in place of the one this launch is given
    testSdkStorage(ApplicationProvider.getApplicationContext<Context>())
        .dir(SdkDir.REMOTE_CONFIG)
        .toFile()
        .listFiles()
        ?.forEach { it.delete() }
    runTest(
        instrumentedConfig = instrumentedConfig,
        persistedRemoteConfig = remoteConfig,
        setupAction = setupAction,
        preSdkStartAction = preSdkStartAction,
        testCaseAction = testCaseAction,
        assertAction = assertAction,
        otelExportAssertion = otelExportAssertion,
    )
}

