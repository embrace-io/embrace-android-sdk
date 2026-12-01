package io.embrace.android.embracesdk.testcases.features.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.ReadStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.readStateJournal
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import java.io.File

/**
 * Remote config under which state is captured through the ordered recorder.
 */
internal val RECORDER_ON = RemoteConfig(pctStateV2Enabled = 100.0f, pctMultiFilePersistenceEnabled = 100.0f)

internal const val STATE_STEM = "emb.app.state."
internal const val APPLIED_LIMIT_PREFIX = "emb.private.applied_limit."

/**
 * A rule for whole-SDK tests of the recorder, which only runs on the Kotlin OpenTelemetry SDK. The workers that write and
 * read session parts run inline unless a test holds one back.
 */
internal fun recorderTestRule(
    otelSdkMode: OtelSdkMode = OtelSdkMode.REGULAR,
    ownExporters: SdkIntegrationTestRule.OwnExporters = SdkIntegrationTestRule.OwnExporters.SPANS_AND_LOGS,
): SdkIntegrationTestRule = SdkIntegrationTestRule(
    otelSdkMode = otelSdkMode,
    embraceSetupInterfaceSupplier = {
        EmbraceSetupInterface(workersToFake = INLINE_WORKERS).apply {
            INLINE_WORKERS.forEach { getFakedWorkerExecutor(it).blockingMode = false }
        }
    },
    ownExporters = ownExporters,
)

internal val INLINE_WORKERS = listOf(
    Worker.Background.SessionPersistenceWorker,
    Worker.Background.NonIoRegWorker,
    Worker.Background.IoRegWorker,
    Worker.Background.StateEventWorker,
)

internal fun Span.attr(key: String): String? = attributes?.singleOrNull { it.key == key }?.data

internal fun Log.attr(key: String): String? = attributes?.singleOrNull { it.key == key }?.data

internal fun Envelope<SessionPartPayload>.changeLog(): Span = findSpansByName("emb-states").single()

internal fun Envelope<SessionPartPayload>.changeLogOrNull(): Span? = findSpansByName("emb-states").singleOrNull()

internal fun Envelope<SessionPartPayload>.limitCount(name: String): String? =
    findSessionPartSpan().attr("$APPLIED_LIMIT_PREFIX$name.drop")

/**
 * The value each state has in a packed stamp, with whether it is marked as made up by the SDK.
 */
internal fun unpack(packed: String): Map<String, Pair<String, Boolean>> {
    val states = LinkedHashMap<String, Pair<String, Boolean>>()
    val name = StringBuilder()
    val value = StringBuilder()
    var inValue = false
    var generated = false
    var index = 0
    fun finish() {
        states[name.toString()] = value.toString() to generated
        name.setLength(0)
        value.setLength(0)
        inValue = false
        generated = false
    }
    while (index < packed.length) {
        val ch = packed[index]
        when {
            ch == '\\' -> {
                index++
                (if (inValue) value else name).append(packed[index])
            }

            ch == ';' -> finish()
            !inValue && (ch == '=' || ch == '~') -> {
                inValue = true
                generated = ch == '~'
            }

            else -> (if (inValue) value else name).append(ch)
        }
        index++
    }
    if (name.isNotEmpty() || inValue) {
        finish()
    }
    return states
}

internal fun Log.stateValues(): Map<String, String> = unpack(checkNotNull(attr("emb.app.state.packed"))).mapValues { it.value.first }

internal fun Log.stateSequence(): Long = checkNotNull(attr("emb.app.state.seq")).toLong()

/**
 * Every state's value at [sequence], worked out from this change log alone: its opening values with each listed change up to
 * that number applied.
 */
internal fun Span.valuesAt(sequence: Long): Map<String, String> {
    val values = LinkedHashMap<String, String>()
    attributes.orEmpty().forEach { attribute ->
        val key = checkNotNull(attribute.key)
        if (key.startsWith("emb.app.state.initial_value.")) {
            values[key.removePrefix("emb.app.state.initial_value.")] = checkNotNull(attribute.data)
        }
    }
    events.orEmpty().forEach { event ->
        val attributes = checkNotNull(event.attributes).associate { it.key to it.data }
        if (checkNotNull(attributes["emb.app.state.seq"]).toLong() <= sequence) {
            values[checkNotNull(event.name).removePrefix("emb-state-")] = checkNotNull(attributes["emb.app.state.new_value"])
        }
    }
    return values
}

internal fun Span.eventSequences(): List<Long> = events.orEmpty().map { event ->
    checkNotNull(event.attributes?.single { it.key == "emb.app.state.seq" }?.data).toLong()
}

internal fun Span.eventsOf(state: String): List<Map<String?, String?>> = events.orEmpty()
    .filter { it.name == "emb-state-$state" }
    .map { event -> checkNotNull(event.attributes).associate { it.key to it.data } }

/**
 * The last number a part's change log reached: where it opened, plus what it lists, plus what it counts and does not list.
 */
internal fun Span.closingSequence(): Long =
    checkNotNull(attr("emb.app.state.initial_seq")).toLong() + events.orEmpty().size +
        (attr("emb.app.state.dropped_changes")?.toLong() ?: 0L)

internal fun Span.notInSessionTotal(): Long = attributes.orEmpty()
    .filter { checkNotNull(it.key).startsWith("emb.app.state.not_in_session_count.") }
    .sumOf { checkNotNull(it.data).toLong() }

/**
 * The directories of the session parts on disk, oldest first.
 */
internal fun partDirsOnDisk(): List<File> {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val sessionsDir = testSdkStorage(context).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()
    return (sessionsDir.list() ?: emptyArray())
        .mapNotNull(SessionPartDirectory::fromDirName)
        .sortedWith(SessionPartDirectory.comparator)
        .map { File(sessionsDir, it.dirName) }
}

internal fun journalOnDisk(partDir: File): ReadStateJournal = readStateJournal(partDir)

internal fun journalFile(partDir: File): File = File(partDir, "state_journal.pb")
