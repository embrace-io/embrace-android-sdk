package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.envelope.metadata.EnvelopeMetadataSource
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.envelope.session.SESSION_ENVELOPE_TYPE
import io.embrace.android.embracesdk.internal.envelope.session.SESSION_ENVELOPE_VERSION
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.orchestrator.SessionPartWriterImpl.Companion.MAX_CARRIED_OVER_SPANS
import io.embrace.android.embracesdk.internal.session.orchestrator.TelemetryWriteScheduler.WriteStrategy
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectoryStore
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTracker
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalWriter
import io.embrace.android.embracesdk.internal.spans.CurrentSessionPartSpan
import io.embrace.android.embracesdk.internal.state.StateJournal
import io.embrace.android.embracesdk.internal.state.StateJournalProgress
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File

/**
 * Writes session part telemetry to disk, if multi-file persistence mode is enabled.
 * All filesystem work is queued on a single-threaded [worker]. A queued write that is superseded
 * before it runs is cancelled to avoid duplicate work.
 */
class SessionPartWriterImpl(
    private val sessionsDir: Lazy<File>,
    private val worker: BackgroundWorker,
    private val configService: ConfigService,
    private val uuidSource: UuidSource,
    private val clock: Clock,
    private val errorHandler: ErrorHandler,
    private val resourceSource: EnvelopeResourceSource,
    private val metadataSource: EnvelopeMetadataSource,
    private val currentSessionPartSpan: CurrentSessionPartSpan,
    private val inFlightSpanSource: () -> List<EmbraceSdkSpan>,
    private val telemetryService: InternalTelemetryService,
    private val directoryStore: SessionPartDirectoryStore =
        SessionPartDirectoryStore(sessionsDir, worker, clock, errorHandler),
    private val writeTracker: SessionPartWriteTracker = SessionPartWriteTracker(),
    private val onWritesComplete: () -> Unit = {},

    /**
     * Where state is journaled, the recorder whose journal this writer begins and ends with each part, and what to tell
     * once a journal has been written to. Null where it is not, and no journal is then made.
     */
    private val stateRecorder: StateRecorder? = null,
    private val onStateJournalProgress: () -> Unit = {},
) : SessionPartWriter {

    internal companion object {
        private const val CRASH_DRAIN_TIMEOUT_MS: Long = 3000
        private const val MAX_CARRIED_OVER_SPANS: Int = 1000
        private const val CARRIED_OVER_SPAN_LIMIT_TYPE: String = "carried_over_span"

        /**
         * Shorter than the span write delays: user info and resource changes are rare, so a change is
         * persisted sooner at little cost, while a burst of them still coalesces into one write of the
         * metadata file, which also holds the native symbol map.
         */
        const val METADATA_WRITE_DELAY_MS: Long = 500
        const val SPAN_SNAPSHOT_WRITE_DELAY_MS: Long = 2000
        const val COMPLETED_SPAN_WRITE_DELAY_MS: Long = 2000

        /**
         * What a journal that stopped before the end of its part is counted under in the SDK's own telemetry.
         */
        const val STATE_JOURNAL_STOPPED_LIMIT_TYPE: String = "state_journal"
    }

    /**
     * The writers for the session part that telemetry is currently written to. Each targets one
     * fixed directory, so a write that was queued for a session part cannot land in a later one.
     */
    @Volatile
    private var current: PartWriters? = null

    @Volatile
    private var processTerminating = false

    @Volatile
    private var closed = false

    @Volatile
    private var resourceListenerRegistered = false

    private val bufferLock = Any()
    private val carriedOverSpans = ArrayDeque<Span>()

    /**
     * A part that has ended while whatever changes the session part may still start the next one. Its journal stays open
     * until then, so that one step closes it and opens the next part's and no state change falls between the two.
     * Guarded by [bufferLock].
     */
    private var ending: PartWriters? = null

    override fun onSessionPartStarted(timestamp: Long, userSessionId: String, sessionPartId: String) {
        if (!acceptingWrites()) {
            return
        }
        EmbTrace.trace("mf-part-started") {
            val writers = PartWriters(
                SessionPartDirectory(
                    timestamp = timestamp,
                    uuid = uuidSource.createUuid(),
                    userSessionId = userSessionId,
                    sessionPartId = sessionPartId,
                ),
            )

            writeTracker.markWriting(writers.directory)
            directoryStore.create(writers.directory)

            synchronized(bufferLock) {
                // a part should always end before the next one starts. the orphan is dropped before
                // it is finished, so a failure to finish it cannot leave it as the current part
                val orphan = current
                if (orphan != null) {
                    current = null
                    reportMissedEnd("Session part started before the previous one ended")
                }
                val ended = ending
                ending = null

                // the part's folder and writers exist, so its journal can begin: whichever journal was open is closed and
                // this one opened as one step
                stateRecorder?.changeJournal(writers.stateJournal, timestamp)
                ended?.let { finish(it, crashing = false) }
                orphan?.let { finish(it, crashing = false) }

                // Change what `current` is and queue the metadata write for the new session part, then the spans to be carried over
                current = writers
                queueMetadataWrite(writers, WriteStrategy.IMMEDIATE)
                if (carriedOverSpans.isNotEmpty()) {
                    writers.completedSpanWrites.write(WriteStrategy.IMMEDIATE, carriedOverSpans.toList())
                    carriedOverSpans.clear()
                }
            }

            queueSpanSnapshotsSeed(writers)
            registerResourceChangeListener()
        }
    }

    override fun onSessionPartEnded(sessionPartId: String, crashing: Boolean) {
        if (!acceptingWrites()) {
            return
        }
        EmbTrace.trace("mf-part-ended") {
            val writers = synchronized(bufferLock) {
                val ref = current ?: run {
                    if (!closed) {
                        errorHandler.trackSdkError(
                            SdkErrorType.SessionPartEndUnexpected,
                            IllegalStateException("Session part ended with no current part"),
                        )
                    }
                    return
                }
                if (ref.directory.sessionPartId != sessionPartId) {
                    reportMissedEnd("Session part ended after another had started")
                    return
                }
                current = null
                if (stateRecorder != null) {
                    if (crashing) {
                        // no part follows a crash, so the journal is closed here
                        stateRecorder.changeJournal(null, 0L)
                    } else {
                        ending = ref
                    }
                }
                ref
            }
            if (stateRecorder != null && !crashing) {
                // the next part may start in this same change of part, so the journal is closed with that step
                writers.flushPendingWrites()
                return
            }
            finish(writers, crashing)
        }
    }

    override fun onSessionPartTransitionSettled() {
        val ended = synchronized(bufferLock) {
            val ref = ending ?: return
            ending = null
            stateRecorder?.changeJournal(null, 0L)
            ref
        }
        if (acceptingWrites()) {
            finish(ended, crashing = false)
        }
    }

    private fun finish(writers: PartWriters, crashing: Boolean) {
        writers.flushPendingWrites()

        if (processTerminating) {
            return
        }
        worker.submit {
            writers.seal()
            writeTracker.markComplete(writers.directory)

            if (!crashing && !processTerminating) {
                notifyWritesComplete()
            }
        }
    }

    private fun reportMissedEnd(msg: String) =
        errorHandler.trackSdkError(SdkErrorType.SessionPartEndMissed, IllegalStateException(msg))

    override fun onMetadataChanged() {
        if (!acceptingWrites()) {
            return
        }
        queueMetadataWrite(current ?: return, WriteStrategy.DEBOUNCED)
    }

    /**
     * Ownership means accepted rather than written: the batch is queued onto the [worker] or held
     * for the next part. An empty batch counts as owned.
     */
    override fun onSpanCompleted(spans: List<Span>): Boolean {
        if (!acceptingWrites()) {
            return false
        }
        if (spans.isEmpty()) {
            return true
        }
        val writers = current ?: synchronized(bufferLock) {
            current ?: run {
                carryOver(spans)
                return true
            }
        }
        writers.completedSpanWrites.write(WriteStrategy.DEBOUNCED, spans)
        return true
    }

    override fun onSpanSnapshotChanged(span: EmbraceSdkSpan) {
        if (!acceptingWrites()) {
            return
        }
        EmbTrace.trace("mf-span-snapshot-changed") {
            val writers = current ?: return@trace
            when {
                span.isRecording -> writers.spanSnapshotWrites.write(WriteStrategy.DEBOUNCED, span)
                else -> writers.spanSnapshotWrites.remove(span)
            }
        }
    }

    private fun onResourceChanged() {
        if (!acceptingWrites()) {
            return
        }
        queueMetadataWrite(current ?: return, WriteStrategy.DEBOUNCED)
    }

    override fun onCrash() {
        if (!persistenceEnabled() || processTerminating) {
            return
        }
        EmbTrace.trace("mf-flush-writes") {
            processTerminating = true

            // flush then wait for pending writes
            current?.flushPendingWrites()
            worker.shutdownAndWait(CRASH_DRAIN_TIMEOUT_MS)
        }
    }

    override fun close() {
        closed = true
        val writers = synchronized(bufferLock) {
            stateRecorder?.changeJournal(null, 0L)
            (current ?: ending).also {
                current = null
                ending = null
            }
        } ?: return
        writers.flushPendingWrites()
        if (!processTerminating) {
            worker.submit { writers.seal() }
        }
    }

    /**
     * Subscribes to resource changes so the metadata on disk keeps up with them. Registration
     * happens at most once as the listener outlives any one session part, and is deferred to the
     * [worker] because building a resource can touch the filesystem.
     *
     * The resource handed to the listener is discarded: each write rebuilds it, so the newest
     * resource wins even if two changes are delivered out of order.
     */
    private fun registerResourceChangeListener() {
        if (resourceListenerRegistered) {
            return
        }
        resourceListenerRegistered = true
        execute(null, SdkErrorType.SessionMetadataWriteFail, { worker.submit(it) }) {
            resourceSource.addChangeListener { _ -> onResourceChanged() }
        }
    }

    private fun queueMetadataWrite(writers: PartWriters, timing: WriteStrategy) =
        EmbTrace.trace("mf-queue-metadata") {
            if (!processTerminating) {
                writers.metadataWrites.write(timing, MetadataChange)
            }
        }

    /**
     * Seeds the snapshot file with everything in flight when a session part starts. This is the one
     * write that knows it holds the complete set, so it goes straight to the worker rather than
     * through [PartWriters.spanSnapshotWrites], which can only append what it drains.
     */
    private fun queueSpanSnapshotsSeed(writers: PartWriters) = EmbTrace.trace("mf-queue-span-snapshots") {
        val spans = errorHandler.guardSdkCode(SdkErrorType.SpanSnapshotsWriteFail, null, inFlightSpanSource) ?: return@trace
        execute(writers, SdkErrorType.SpanSnapshotsWriteFail, { worker.submit(it) }) {
            writers.spanSnapshots.write(writers.snapshotsOf(spans))
        }
    }

    /**
     * Holds [spans] until the next session part starts. Spans beyond [MAX_CARRIED_OVER_SPANS] are
     * dropped, as is a session span: it belongs to the part that was current when it stopped, and a
     * part holding two session spans cannot be read back.
     */
    internal fun carryOver(spans: List<Span>) {
        spans.forEach { span ->
            if (span.hasEmbraceAttribute(EmbType.Ux.Session)) {
                reportOrphanedSessionSpan()
            } else if (carriedOverSpans.size >= MAX_CARRIED_OVER_SPANS) {
                telemetryService.trackAppliedLimit(CARRIED_OVER_SPAN_LIMIT_TYPE, AppliedLimitType.DROP)
            } else {
                carriedOverSpans.add(span)
            }
        }
    }

    /**
     * Handles [spans] that were queued on a part that sealed before they could be written. In this
     * scenario they are written to the current part straight away or are held if no part is active.
     */
    internal fun redirect(spans: List<Span>) {
        val writers = current ?: synchronized(bufferLock) {
            current ?: return carryOver(spans)
        }
        val (sessionSpans, others) = spans.partition { it.hasEmbraceAttribute(EmbType.Ux.Session) }
        sessionSpans.forEach { reportOrphanedSessionSpan() }
        if (others.isNotEmpty()) {
            writers.completedSpans.write(others)
        }
    }

    private fun reportOrphanedSessionSpan() = errorHandler.trackSdkError(
        SdkErrorType.OrphanedSessionSpan,
        IllegalStateException("Session span completed with no session part to write it to"),
    )

    /**
     * Runs [action] on the [worker] via [submit], guarded by [guard].
     */
    private fun execute(
        writers: PartWriters?,
        errorType: SdkErrorType,
        submit: (Runnable) -> Unit,
        action: () -> Unit,
    ) {
        val task = guard(errorType) { writers?.abandoned == true }(Runnable(action))
        if (!processTerminating) {
            submit(task)
        }
    }

    /**
     * Wraps a write so that it is dropped once [abandoned] reports the session part is done with,
     * and so that a failure is tracked as an SDK error rather than escaping onto the [worker].
     */
    internal fun guard(
        errorType: SdkErrorType,
        abandoned: () -> Boolean = { false },
    ): (Runnable) -> Runnable = { task ->
        Runnable {
            if (!abandoned()) {
                errorHandler.guardSdkCode(errorType, task::run)
            }
        }
    }

    /**
     * Signals that a session part is fully written.
     */
    private fun notifyWritesComplete() {
        errorHandler.guardSdkCode(SdkErrorType.SessionPartWritesCompleteFail) { onWritesComplete() }
    }

    private fun persistenceEnabled(): Boolean =
        configService.config.persistence.multiFileEnabled

    /**
     * Whether new telemetry should still be recorded. [onCrash] flushes what already exists and
     * then seals the writer: the [worker] is shut down at that point and the process is about to
     * die, so anything that happens afterwards is dropped rather than queued onto a dead worker.
     */
    private fun acceptingWrites(): Boolean = persistenceEnabled() && !processTerminating

    private inner class PartWriters(val directory: SessionPartDirectory) {

        @Volatile
        var sealed: Boolean = false

        private val target = SessionPartWriteTarget(sessionsDir, clock) { directory }

        /**
         * Whether nothing more should be written for this part: it has either been fully written,
         * or the directory is not on disk.
         */
        val abandoned: Boolean
            get() = sealed || target.failed

        val sessionSpanId: String? = currentSessionPartSpan.current()?.spanId

        val metadata = SessionMetadataWriter(
            target = target,
            metadataSource = metadataSource::getEnvelopeMetadata,
            resourceSource = resourceSource::getEnvelopeResource,
            envelopeVersion = SESSION_ENVELOPE_VERSION,
            envelopeType = SESSION_ENVELOPE_TYPE,
            sharedLibSymbolMappingSource = { configService.nativeSymbolMap },
            errorHandler = errorHandler,
        )

        val completedSpans = CompletedSpansWriter(target, errorHandler)
        val spanSnapshots = SpanSnapshotsWriter(target, errorHandler)
        val stateJournal: PartStateJournal? = stateRecorder?.let { PartStateJournal(target) { sealed } }

        val metadataWrites = TelemetryWriteScheduler(
            worker = worker,
            delayMs = METADATA_WRITE_DELAY_MS,
            queue = metadataChangeQueue(),
            guard = guard(SdkErrorType.SessionMetadataWriteFail) { abandoned },
            onWrite = { metadata.write() },
        )

        val completedSpanWrites = TelemetryWriteScheduler(
            worker = worker,
            delayMs = COMPLETED_SPAN_WRITE_DELAY_MS,
            queue = completedSpansQueue(),
            guard = guard(SdkErrorType.CompletedSpansWriteFail),
            onWrite = ::writeCompletedSpans,
        )

        val spanSnapshotWrites = TelemetryWriteScheduler(
            worker = worker,
            delayMs = SPAN_SNAPSHOT_WRITE_DELAY_MS,
            queue = spanSnapshotsQueue(),
            guard = guard(SdkErrorType.SpanSnapshotsWriteFail) { abandoned },
            onWrite = ::writeSpanSnapshots,
        )

        fun flushPendingWrites() {
            metadataWrites.flush()
            completedSpanWrites.flush()
            spanSnapshotWrites.flush()
            stateJournal?.flush()
        }

        fun snapshotsOf(spans: List<EmbraceSdkSpan>): List<Span> =
            spans.filter { it.spanId == sessionSpanId || !it.isSessionSpan() }
                .mapNotNull(EmbraceSdkSpan::snapshot)

        private fun EmbraceSdkSpan.isSessionSpan(): Boolean = hasEmbraceAttribute(EmbType.Ux.Session)

        private fun writeSpanSnapshots(spans: List<EmbraceSdkSpan>) {
            val snapshots = snapshotsOf(spans)
            if (snapshots.isNotEmpty()) {
                spanSnapshots.append(snapshots) { snapshotsOf(inFlightSpanSource()) }
            }
        }

        private fun writeCompletedSpans(spans: List<Span>) {
            when {
                spans.isEmpty() -> Unit
                sealed -> redirect(spans)
                else -> completedSpans.write(spans)
            }
        }

        /**
         * Marks this part as fully written and releases the files held open for it.
         * This must run on the [worker] so that it cannot overlap a write still queued for the part.
         */
        fun seal() {
            sealed = true
            completedSpans.close()
            spanSnapshots.close()
            stateJournal?.close()
        }
    }

    /**
     * One session part's state journal: records are queued in the order they are handed over, and the one [worker] that
     * writes the part's files appends them in that order. Handing a record over only inserts into a queue, since the
     * recorder does so while holding its lock.
     */
    private inner class PartStateJournal(
        target: SessionPartWriteTarget,
        sealed: () -> Boolean,
    ) : StateJournal {

        override val progress = StateJournalProgress()

        private val writer = StateJournalWriter(
            target = target,
            errorHandler = errorHandler,
            progress = progress,
            onStopped = {
                telemetryService.trackAppliedLimit(STATE_JOURNAL_STOPPED_LIMIT_TYPE, AppliedLimitType.DROP)
            },
        )

        private val writes = TelemetryWriteScheduler(
            worker = worker,
            delayMs = 0L,
            queue = OrderedTelemetryQueue<StateJournalRecord>(),
            guard = guard(SdkErrorType.StateJournalWriteFail, sealed),
            onWrite = { records ->
                try {
                    writer.write(records)
                } finally {
                    onStateJournalProgress()
                }
            },
        )

        override fun append(record: StateJournalRecord) {
            writes.write(WriteStrategy.IMMEDIATE, record)
        }

        fun flush() = writes.flush()

        fun close() = writer.close()
    }
}
