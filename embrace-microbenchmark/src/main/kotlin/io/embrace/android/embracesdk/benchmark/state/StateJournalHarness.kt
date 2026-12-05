package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.model.StateDeclaration
import io.embrace.android.embracesdk.internal.state.model.StateUpdate
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorder
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File
import java.util.concurrent.ScheduledExecutorService

/**
 * A recorder of state with [stateCount] states, each journaled to a real file inside a per-part directory under
 * [sessionsDir], for measuring what recording and journaling a change costs.
 *
 * @param journalExecutor runs the journal's writes: a real thread, one that is held, or the caller's own
 */
internal class StateJournalHarness(
    private val stateCount: Int,
    private val sessionsDir: File,
    journalExecutor: ScheduledExecutorService,
    private val telemetry: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
) {
    private var timeMs = START_MS
    private val clock = Clock { timeMs }
    private val worker = BackgroundWorker(journalExecutor)
    private var parts = 0
    private var lastPart: SessionPartDirectory? = null

    val recorder = StateRecorder(
        clock = clock,
        processIdentifier = { PROCESS },
        telemetry = telemetry,
        replay = null,
        globalChangeLimit = StateRecorder.GLOBAL_CHANGE_LIMIT,
    )

    private val declarations = List(stateCount) { index ->
        StateDeclaration(
            name = "state-$index",
            changeLimit = StateRecorder.GLOBAL_CHANGE_LIMIT,
            attributeKeys = emptyList(),
            hostedReports = null,
        )
    }

    /**
     * Declares every state with a first value, as each data source does when it starts.
     */
    fun declareStates() {
        declarations.forEachIndexed { index, declaration ->
            recorder.onDeclaration(declaration)
            change(index, "initial")
        }
    }

    /**
     * Reports that the state at [index] took the value [text], as its data source would.
     */
    fun change(index: Int, text: String) {
        timeMs++
        recorder.onUpdate(
            StateUpdate(
                declaration = declarations[index % stateCount],
                value = StateValue.of(text, generated = false),
                timestampMs = timeMs,
                attributes = emptyMap(),
                reportedDrops = 0,
            ),
        )
    }

    /**
     * Makes the journal of a next session part, in a folder of its own. Nothing of this is the SDK's work at a
     * change of part, so it is done ahead of what is measured.
     */
    fun prepareJournal(): StateJournalWriter {
        timeMs++
        val directory = SessionPartDirectory(
            timestamp = timeMs,
            uuid = "part-${parts++}",
            userSessionId = USER_SESSION,
            sessionPartId = "p$parts",
        )
        File(sessionsDir, directory.dirName).mkdirs()
        lastPart = directory
        val target = SessionPartWriteTarget(lazy { sessionsDir }, clock) { directory }
        return StateJournalWriter.create(target, worker, telemetry, errorHandler)
    }

    /**
     * Ends the session part in progress, if there is one, and starts the next, whose journal is [next].
     */
    fun changePart(next: StateJournalWriter) {
        recorder.changeJournal(next, timeMs)
    }

    /**
     * Ends the session part in progress and starts no other.
     */
    fun endPart() {
        timeMs++
        recorder.changeJournal(null, timeMs)
    }

    /**
     * The folder of the part that was started last.
     */
    fun lastPartDir(): File = File(sessionsDir, checkNotNull(lastPart).dirName)

    companion object {
        const val PROCESS = "0123456789abcdef0123456789abcdef"
        const val USER_SESSION = "fedcba9876543210fedcba9876543210"
        const val START_MS = 1_700_000_000_000L
    }
}
