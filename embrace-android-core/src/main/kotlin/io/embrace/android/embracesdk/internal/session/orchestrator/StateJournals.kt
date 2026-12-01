package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.journal.JournalStreams
import io.embrace.android.embracesdk.internal.state.journal.JournalWriter
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File

/**
 * What the session part writer needs to keep a state journal in each part's folder.
 *
 * @param onProgress told whenever a journal appended records or stopped; it may run under the recorder's lock, so it must
 * only schedule work
 */
class StateJournals(
    val recorder: StateRecorder,
    private val counter: StateCounter,
    private val errorHandler: ErrorHandler,
    private val onProgress: (JournalWriter) -> Unit = {},
    private val streams: JournalStreams = JournalStreams.Files,
) {
    fun newWriter(worker: BackgroundWorker, fileSource: () -> File?): JournalWriter = JournalWriter(
        fileSource = fileSource,
        worker = worker,
        counter = counter,
        errorHandler = errorHandler,
        onProgress = onProgress,
        streams = streams,
    )
}
