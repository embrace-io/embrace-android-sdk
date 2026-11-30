package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.internal.capture.state.endedUnder
import io.embrace.android.embracesdk.internal.capture.state.toChangeLogSpan
import io.embrace.android.embracesdk.internal.capture.state.toDeadProcessStamp
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeResult
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeService
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectoryStore
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTracker
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalContents
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalRead
import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamps
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import java.io.File
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Reads any session parts that were persisted on disk in multi-file persistence mode,
 * reconstructs each one into an envelope, and hands it to the [IntakeService] for delivery. A
 * session part is deleted once intake has stored it.
 *
 * Parts are delivered in order, and a part that can't be stored in the storage layer will block
 * subsequent parts from being processed. Therefore, we delete any part for which intake failure
 * is unrecoverable, and for those that may succeed on a retry, we keep it and stop the pass so
 * the next intake pass tries it again (but just once). The pass stops so newer session parts
 * won't be processed until this failed one has a chance to retry. A second failure is treated
 * like it were unrecoverable, biasing to unblocking the delivery queue for new session parts
 * over trying to reprocess a part that may never succeed.
 *
 * An intake that times out is treated the same way: the pass stops, the next pass waits on that
 * same intake once more, and if it still hasn't finished, the intake is cancelled and the part is
 * deleted.
 *
 * A part left by a process that has since died is resurrected by [deadPartResurrector] before it is
 * sent to the intake service. A resurrected part is complete and can be intaken by any intake pass.
 * This means that if the initial intake pass at SDK start is aborted, the only intake pass that
 * will look for incomplete, dead session parts to be resurrected, a resurrected part can be picked
 * up by any subsquent pass because it is just a regular, completed session part to be delivered.
 */
class SessionPartReader(
    internal val sessionsDir: Lazy<File>,
    internal val directoryStore: SessionPartDirectoryStore,
    private val reconstructionService: SessionReconstructionService,
    private val intakeService: IntakeService,
    internal val writeTracker: SessionPartWriteTracker,
    private val deadPartResurrector: MultiFileDeadPartResurrector,
    private val processIdProvider: () -> String,
    private val configService: ConfigService,
    private val errorHandler: ErrorHandler,
    private val telemetryService: InternalTelemetryService? = null,

    /**
     * Where the state a dead process last recorded is left for the log about that process to pick up.
     */
    private val deadProcessStateStamps: DeadProcessStateStamps? = null,
) {
    /**
     * The session parts whose intake attempt has failed at least once.
     */
    private val failed: MutableSet<SessionPartDirectory> = Collections.newSetFromMap(ConcurrentHashMap())

    /**
     * The session parts whose intake started but didn't finish, either because of timeout or thread interruption.
     * These should not be counted as failures. A part whose intake times out is waited on once more,
     * and an interrupted wait doesn't count towards that.
     */
    private val incomplete: MutableMap<SessionPartDirectory, PendingIntake> = ConcurrentHashMap()

    /**
     * The session parts whose state journal has been counted as one that could not be used.
     */
    private val unusableJournals: MutableSet<SessionPartDirectory> =
        Collections.newSetFromMap(ConcurrentHashMap<SessionPartDirectory, Boolean>())

    /**
     * Reads every completed session part on disk, returning only once each one has been handed to
     * the [IntakeService] and stored. Never throws: callers run this inline on their own critical
     * path and have to keep going regardless of what the read layer does.
     *
     * This performs disk I/O and waits on intake, so the caller is responsible for already being on
     * a background thread, and for not calling it from a thread that intake itself runs on.
     *
     * [performingResurrection] is set by the pass at launch, before this process has persisted any
     * part of its own. Only then is a part that does not record its process treated as dead.
     */
    fun readPersistedSessionParts(performingResurrection: Boolean = false) {
        if (!configService.config.persistence.multiFileEnabled) {
            deletePersistedSessionParts()
            return
        }
        EmbTrace.trace("mf-read-session-parts") {
            errorHandler.guardSdkCode(SdkErrorType.SessionPartReadFail) {
                val stored = directoryStore.storedDirectories()

                // Forget failed and incomplete parts that have since left the disk some other way, so these only hold
                // parts that can still be retried
                val storedSet = stored.toSet()
                failed.retainAll(storedSet)
                incomplete.keys.retainAll(storedSet)

                val directories = stored
                    .filterNot(writeTracker::isWriting)
                    .sortedWith(SessionPartDirectory.comparator)

                // the last part of each user session on disk, which is the one a terminated user
                // session's final-part attributes go on
                val lastPartsOfUserSessions = stored
                    .groupBy(SessionPartDirectory::userSessionId)
                    .values
                    .mapNotNullTo(HashSet()) { parts -> parts.maxWithOrNull(SessionPartDirectory.comparator) }

                for (directory in directories) {
                    val proceed = errorHandler.guardSdkCode(SdkErrorType.SessionPartReadFail, true) {
                        deliver(
                            directory = directory,
                            isLastPartOfUserSession = directory in lastPartsOfUserSessions,
                            performingResurrection = performingResurrection,
                        )
                    }

                    if (!proceed) {
                        break
                    }
                }
            }
        }
    }

    /**
     * The session part ids of every part on disk, which includes the dead parts no pass has
     * delivered yet.
     */
    fun storedSessionPartIds(): Set<String> =
        errorHandler.guardSdkCode(SdkErrorType.SessionPartReadFail, emptySet()) {
            directoryStore.storedDirectories().mapTo(HashSet(), SessionPartDirectory::sessionPartId)
        }

    private fun deletePersistedSessionParts() {
        EmbTrace.trace("mf-delete-session-parts") {
            errorHandler.guardSdkCode(SdkErrorType.SessionPartReadFail) {
                sessionsDir.value.deleteRecursively()
            }
        }
    }

    /**
     * Hands the session part's telemetry to the intake service, and removes it from disk once intake
     * has stored it. Returns whether the pass may move on to the next part.
     *
     * In the case the storage layer fails to store the session part, the specific outcome from the
     * intake attempt determines what we do with the session part data:
     *
     * - Storage not attempted or intake thread interrupted: data kept
     * - Intake cancelled: data kept, intake pass stopped
     * - First recoverable failure or timeout: data kept, intake pass stopped, retried on next intake
     * - Unrecoverable failure or second failure/timeout: data deleted
     *
     * A dead part that cannot be resurrected is deleted, as is one that cannot be reconstructed.
     */
    private fun deliver(
        directory: SessionPartDirectory,
        isLastPartOfUserSession: Boolean,
        performingResurrection: Boolean,
    ): Boolean {
        val intake = incomplete.remove(directory) ?: run {
            // a state journal is only read by a launch that itself runs the newer state model. Any other launch delivers the
            // part without it, and the journal goes when the part's directory does
            val part = reconstructionService.reconstruct(directory, readStateJournal = configService.stateV2Enabled)
            if (part == null) {
                // No need to log as the failed construction is recorded elsewhere
                directoryStore.delete(directory)
                return true
            }
            val deliverable = deliverable(
                envelope = part.envelope,
                directory = directory,
                isLastPartOfUserSession = isLastPartOfUserSession,
                performingResurrection = performingResurrection,
                lastWrittenMs = part.lastWrittenMs,
                stateJournal = part.stateJournal?.let { usableStateJournal(directory, it) },
            ) ?: return true
            val task = intakeService.take(
                intake = deliverable.envelope,
                metadata = directory.createMetadata(deliverable.processIdentifier),
                onStored = { directoryStore.delete(directory) },
            )
            PendingIntake(task, deliverable.afterStored)
        }

        val result = try {
            intake.task.get(INTAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (exc: TimeoutException) {
            errorHandler.trackSdkError(SdkErrorType.IntakeFail, exc)
            return if (intake.timedOut) {
                // The intake has already timed out once, so stop blocking newer parts on it. Cancel it
                // first, so that one still queued can't store the part after newer parts. One already
                // running isn't interrupted, which could cut a write off halfway: it finishes, and the
                // part it stores is only delivered late.
                intake.task.cancel(false)
                deleteSessionPartData(directory, "intake timed out on retry")
                true
            } else {
                // Update the pending intake to note that it has timed out, and so should be
                // deleted if it times out the next time.
                incomplete[directory] = PendingIntake(
                    task = intake.task,
                    afterStored = intake.afterStored,
                    timedOut = true,
                )
                false
            }
        } catch (_: InterruptedException) {
            // An interrupt says nothing about the intake, so keep it as it was without counting it
            Thread.currentThread().interrupt()
            incomplete[directory] = intake
            return false
        } catch (_: CancellationException) {
            // A cancelled intake should stop the intake pass
            return false
        }

        runAfterStored(intake, result)

        return when (result) {
            // No failures mean the intake was successful or not attempted.
            // Either way, we clean up and move onto the next part.
            IntakeResult.STORED, IntakeResult.NOT_ATTEMPTED -> {
                failed.remove(directory)
                true
            }
            IntakeResult.PERMANENT_FAILURE -> {
                deleteSessionPartData(directory, "intake failure unrecoverable")
                true
            }
            IntakeResult.RETRYABLE_FAILURE -> {
                if (failed.add(directory)) {
                    // If a session part has a recoverable failure that hasn't been retried, abort the
                    // pass so it can be retried later
                    false
                } else {
                    // If a session part intake has already been retried, delete it and move on.
                    deleteSessionPartData(directory, "failed intake retry failed again")
                    true
                }
            }
        }
    }

    /**
     * If [intake] stored its part, does what waited on that, such as sending the part's native crash.
     */
    private fun runAfterStored(intake: PendingIntake, result: IntakeResult) {
        if (result == IntakeResult.STORED) {
            errorHandler.guardSdkCode(SdkErrorType.PayloadResurrectionPayloadFail, intake.afterStored)
        }
    }

    private fun deleteSessionPartData(directory: SessionPartDirectory, reason: String) {
        failed.remove(directory)
        directoryStore.delete(directory)
        errorHandler.trackSdkError(
            SdkErrorType.SessionPartReadFail,
            IllegalStateException("Session part data deleted: $reason"),
        )
    }

    /**
     * What to hand over for the part [envelope] was reconstructed from: the envelope itself for a part
     * this process persisted, or the resurrected envelope for a dead part. Returns null if a dead part
     * could not be resurrected, in which case it has been deleted. [lastWrittenMs] is only used to
     * resurrect a dead part.
     */
    private fun deliverable(
        envelope: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        isLastPartOfUserSession: Boolean,
        performingResurrection: Boolean,
        lastWrittenMs: Long?,
        stateJournal: StateJournalContents?,
    ): Deliverable? {
        val recordedProcessIdentifier = envelope.findProcessIdentifier()
        val processIdentifier = recordedProcessIdentifier ?: processIdProvider()
        val isDead = if (recordedProcessIdentifier == null) {
            performingResurrection
        } else {
            recordedProcessIdentifier != processIdProvider()
        }
        return if (isDead) {
            // a span that is both in progress and completed on disk did end, so only the rest were left running
            val completed = envelope.data.spans?.mapNotNullTo(HashSet()) { it.spanId } ?: emptySet()
            val leftRunning = envelope.data.spanSnapshots
                ?.mapNotNullTo(HashSet()) { span -> span.spanId?.takeIf { it !in completed } }
                ?: emptySet()
            resurrect(envelope, directory, processIdentifier, isLastPartOfUserSession, lastWrittenMs)?.let {
                if (stateJournal == null) {
                    Deliverable(it.envelope, processIdentifier, it.afterStored)
                } else {
                    Deliverable(
                        envelope = it.envelope.withDeadProcessState(stateJournal, leftRunning),
                        processIdentifier = processIdentifier,
                        afterStored = stampingDeadProcessLog(directory.sessionPartId, stateJournal, it.afterStored),
                    )
                }
            }
        } else {
            Deliverable(stateJournal?.let(envelope::withStateChangeLog) ?: envelope, processIdentifier)
        }
    }

    /**
     * Returns the usable journal contents of [read], if any. A file that exists and is unusable adds to an SDK counter.
     */
    private fun usableStateJournal(
        directory: SessionPartDirectory,
        read: StateJournalRead,
    ): StateJournalContents? = when (read) {
        is StateJournalRead.Readable -> read.contents
        is StateJournalRead.Absent -> null
        is StateJournalRead.Unusable -> {
            // a part that is read again, after an intake that failed, is still one journal
            if (unusableJournals.add(directory)) {
                telemetryService?.trackAppliedLimit(StateCounts.JOURNAL_UNREAD, AppliedLimitType.DROP)
            }
            null
        }
    }

    /**
     * Wraps [afterStored], which writes the log about the dead process if there is one to write, so that the state the process
     * last recorded is on hand for exactly that log and for nothing written afterwards.
     */
    private fun stampingDeadProcessLog(
        sessionPartId: String,
        journal: StateJournalContents,
        afterStored: () -> Unit,
    ): () -> Unit {
        val stamps = deadProcessStateStamps ?: return afterStored
        val stamp = journal.toDeadProcessStamp() ?: return afterStored
        return {
            stamps.put(sessionPartId, stamp)
            try {
                afterStored()
            } finally {
                stamps.remove(sessionPartId)
            }
        }
    }

    /**
     * Resurrects [deadPart], or deletes it and returns null if it cannot be resurrected. [lastWrittenMs] is
     * when its files were last written, if they record it.
     */
    private fun resurrect(
        deadPart: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        processIdentifier: String,
        isLastPartOfUserSession: Boolean,
        lastWrittenMs: Long?,
    ): MultiFileDeadPartResurrector.ResurrectedPart? {
        val resurrected = errorHandler.guardSdkCode(SdkErrorType.PayloadResurrectionPayloadFail, null) {
            deadPartResurrector.resurrect(
                deadPart = deadPart,
                directory = directory,
                processIdentifier = processIdentifier,
                isLastPartOfUserSession = isLastPartOfUserSession,
                lastWrittenMs = lastWrittenMs,
            )
        }
        if (resurrected == null) {
            deleteSessionPartData(directory, "dead session part could not be resurrected")
        }
        return resurrected
    }

    private fun SessionPartDirectory.createMetadata(processIdentifier: String): StoredTelemetryMetadata = StoredTelemetryMetadata(
        timestamp = timestamp,
        uuid = uuid,
        processIdentifier = processIdentifier,
        envelopeType = SupportedEnvelopeType.SESSION,
        complete = true,
        payloadType = PayloadType.SESSION,
        userSessionId = userSessionId,
        sessionPartId = sessionPartId,
    )

    private fun Envelope<SessionPartPayload>.findProcessIdentifier(): String? =
        getSessionPartSpan()?.attributes?.findAttributeValue(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER)

    /**
     * An intake of a session part, the work for the reader to do once it has stored the part, and
     * whether the reader has already timed out waiting on it.
     */
    private class PendingIntake(
        val task: Future<IntakeResult>,
        val afterStored: () -> Unit,
        val timedOut: Boolean = false,
    )

    /**
     * The envelope to hand over for a session part, the process that persisted the part, and the work
     * for the reader to do once the part has been stored.
     */
    private class Deliverable(
        val envelope: Envelope<SessionPartPayload>,
        val processIdentifier: String,
        val afterStored: () -> Unit = {},
    )

    private companion object {
        private const val INTAKE_TIMEOUT_MS = 5_000L
    }
}

/**
 * Adds the span that lists the part's state changes, built from [journal]. The envelope is returned as it is if the part has
 * no session part span to take the change log's identity and times from.
 */
fun Envelope<SessionPartPayload>.withStateChangeLog(
    journal: StateJournalContents,
): Envelope<SessionPartPayload> {
    val changeLog = getSessionPartSpan()?.let(journal::toChangeLogSpan) ?: return this
    return copy(data = data.copy(spans = data.spans.orEmpty() + changeLog))
}

/**
 * Completes a dead process's part with what its [journal] holds: each span whose ID is in [leftRunning] gets the number it
 * ended under, and the change log is added.
 */
internal fun Envelope<SessionPartPayload>.withDeadProcessState(
    journal: StateJournalContents,
    leftRunning: Set<String>,
): Envelope<SessionPartPayload> {
    val highest = journal.highestSequence
    val spans = data.spans?.map { span ->
        if (span.spanId in leftRunning) span.endedUnder(highest) else span
    }
    return copy(data = data.copy(spans = spans)).withStateChangeLog(journal)
}
