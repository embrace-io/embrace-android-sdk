package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalFile
import io.embrace.android.embracesdk.internal.state.JournalRecord
import io.embrace.android.embracesdk.internal.state.JournalTicket
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateJournal
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import java.io.File

/**
 * A clock that only moves when told to.
 */
internal class SteppingClock(@Volatile var timeMs: Long = START_MS) : Clock {

    override fun now(): Long = timeMs

    fun tick(millis: Long) {
        timeMs += millis
    }

    companion object {
        const val START_MS: Long = 1_726_739_283_136L
    }
}

/**
 * The name of the state at [index]. The first three are the states the SDK has, the rest are made up.
 */
internal fun benchmarkStateName(index: Int): String = when (index) {
    0 -> "screen-automatic"
    1 -> "network"
    2 -> "power"
    else -> "state-${index.toString().padStart(2, '0')}"
}

/**
 * States declared to a recorder, which report their values to it directly as a data source's event would.
 *
 * @param limit each state's limit on changes in a session part
 * @param keys the attribute keys each state declares for its changes
 */
internal class DeclaredStates(
    val recorder: StateRecorder,
    val clock: Clock,
    val count: Int,
    limit: Int = StateDeclarationDefaults.LIMIT,
    keys: List<String> = emptyList(),
) {
    val declarations: List<StateDeclaration> = (0 until count).map { index ->
        StateDeclaration.create(benchmarkStateName(index), limit, keys).also(recorder::onDeclaration)
    }

    private val changesMade = IntArray(count)

    /**
     * Gives every state its first value, as it has before any session part starts.
     */
    fun setInitialValues() {
        for (state in 0 until count) {
            recorder.onUpdate(StateUpdate(declarations[state], StateValue.of("initial-$state"), clock.now()))
        }
    }

    /**
     * Changes [state] to a value it has not had, and returns the text it took. [attributes] are the change's own.
     */
    fun change(state: Int, attributes: Map<String, String> = emptyMap(), value: String? = null): String {
        val made = ++changesMade[state]
        val text = value ?: "value-$state-$made"
        recorder.onUpdate(StateUpdate(declarations[state], StateValue.of(text), clock.now(), attributes))
        return text
    }
}

internal object StateDeclarationDefaults {
    /** The limit of an ordinary state's changes in one session part. */
    const val LIMIT: Int = 100
}

/**
 * A journal that writes each record to the part's file as it is handed over, on the calling thread, so that the bytes on disk are
 * what the SDK's writer leaves behind and nothing waits on a worker.
 */
internal class DirectJournal(val partDir: File) : StateJournal {

    private val file = StateJournalFile(partDir)

    override val stopped: Boolean get() = file.stopped

    override fun append(record: JournalRecord): JournalTicket {
        val ticket = JournalTicket(record)
        ticket.outcome = if (file.append(record)) JournalTicket.APPENDED else JournalTicket.REFUSED
        return ticket
    }

    fun close() = file.close()

    /**
     * The journal's size on disk.
     */
    fun bytesOnDisk(): Long = File(partDir, JOURNAL_FILE_NAME).takeIf(File::exists)?.length() ?: 0L

    companion object {
        /** The name of a part's journal file. */
        const val JOURNAL_FILE_NAME: String = "state_journal.pb"
    }
}

/**
 * A journal that marks every record appended and keeps nothing.
 */
internal object DiscardingJournal : StateJournal {

    override val stopped: Boolean = false

    override fun append(record: JournalRecord): JournalTicket {
        val ticket = JournalTicket(record)
        ticket.outcome = JournalTicket.APPENDED
        return ticket
    }
}
