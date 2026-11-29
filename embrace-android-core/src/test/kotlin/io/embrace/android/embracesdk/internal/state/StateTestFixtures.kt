package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.config.resolved.AppStateConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import java.util.Collections

/**
 * A journal that keeps every record handed to it, with a progress the test controls.
 */
internal class FakeStateJournal : StateJournal {

    override val progress = StateJournalProgress()

    private val handedOver: MutableList<StateJournalRecord> = Collections.synchronizedList(ArrayList())

    val records: List<StateJournalRecord> get() = synchronized(handedOver) { handedOver.toList() }

    val opening: StateJournalRecord.Opening get() = records.filterIsInstance<StateJournalRecord.Opening>().single()

    val changes: List<StateJournalRecord.Change> get() = records.filterIsInstance<StateJournalRecord.Change>()

    val limits: List<StateJournalRecord.LimitReached> get() = records.filterIsInstance<StateJournalRecord.LimitReached>()

    val close: StateJournalRecord.Close? get() = records.filterIsInstance<StateJournalRecord.Close>().singleOrNull()

    override fun append(record: StateJournalRecord) {
        handedOver.add(record)
    }
}

/**
 * Remembers what a [StateChangeListener] is told.
 */
internal class FakeStateChangeListener : StateChangeListener {

    class Opened(
        val progress: StateJournalProgress,
        val ordinal: Int,
        val startTimeMs: Long,
        val snapshot: StateSnapshot,
    )

    class Changed(
        val progress: StateJournalProgress,
        val ordinal: Int,
        val change: StateJournalRecord.Change,
        val snapshot: StateSnapshot,
        val previous: StateValue?,
    )

    val opened: MutableList<Opened> = mutableListOf()
    val changed: MutableList<Changed> = mutableListOf()

    override fun onPartOpened(progress: StateJournalProgress, ordinal: Int, startTimeMs: Long, snapshot: StateSnapshot) {
        opened.add(Opened(progress, ordinal, startTimeMs, snapshot))
    }

    override fun onChange(
        progress: StateJournalProgress,
        ordinal: Int,
        change: StateJournalRecord.Change,
        snapshot: StateSnapshot,
        previous: StateValue?,
    ) {
        changed.add(Changed(progress, ordinal, change, snapshot, previous))
    }
}

private class NamedState(initialValue: String, name: String) : SchemaType.State<String>(initialValue, name)

/**
 * A data source for one state whose values are strings, so that a test can name the state and give its limit and the
 * keys of the attributes a change may carry.
 */
internal class NamedStateDataSource(
    args: InstrumentationArgs,
    name: String,
    limit: Int = 100,
    attributeKeys: List<String> = emptyList(),
    defaultValue: String = DEFAULT_VALUE,
) : StateDataSource<String>(
    args = args,
    stateTypeFactory = { NamedState(it, name) },
    defaultValue = defaultValue,
    maxTransitions = limit,
    changeAttributeKeys = attributeKeys,
) {
    companion object {
        const val DEFAULT_VALUE: String = "initial"
    }
}

/**
 * A recorder listening on a real event bus, and what data sources need to report to it.
 */
internal class StateRig(
    globalLimit: Int = GLOBAL_STATE_CHANGE_LIMIT,
    listener: StateChangeListener? = null,
    val clock: FakeClock = FakeClock(),
) {
    val telemetry = FakeInternalTelemetryService()
    val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    val eventBus = EventBus(errorHandler)
    val recorder = StateRecorder(clock, telemetry, listener, globalLimit).also { it.listenOn(eventBus) }
    val args = FakeInstrumentationArgs(
        configService = FakeConfigService(
            config = EmbraceConfig(
                appState = { AppStateConfig(enabled = { true }) },
                persistence = { PersistenceConfig(multiFileEnabled = { true }) },
            ),
        ),
        errorHandler = errorHandler,
        clock = clock,
        telemetryService = telemetry,
        eventBus = eventBus,
    )

    /**
     * Makes the data source for a state and starts its capture, which gives the state its first value.
     */
    fun start(
        name: String,
        limit: Int = 100,
        attributeKeys: List<String> = emptyList(),
        defaultValue: String = NamedStateDataSource.DEFAULT_VALUE,
    ): NamedStateDataSource = create(name, limit, attributeKeys, defaultValue).also { it.onDataCaptureEnabled() }

    /**
     * Makes the data source for a state without starting its capture.
     */
    fun create(
        name: String,
        limit: Int = 100,
        attributeKeys: List<String> = emptyList(),
        defaultValue: String = NamedStateDataSource.DEFAULT_VALUE,
    ): NamedStateDataSource = NamedStateDataSource(args, name, limit, attributeKeys, defaultValue)

    fun appliedLimitCount(type: String): Int = telemetry.appliedLimits.count { it.first == type }
}
