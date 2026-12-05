package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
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
import io.embrace.android.embracesdk.internal.otel.spans.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.persistence.DecodedStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectoryStore
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTracker
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.StateChangeLogSpanBuilder
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalReadResult
import io.embrace.android.embracesdk.internal.state.StateV2Constants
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
    private val changeLogSpanBuilder: (DecodedStateJournal, Span) -> Span? = StateChangeLogSpanBuilder::build,
) {
    /**
     * The session parts whose intake attempt has failed at least once.
     */
    private val failed: MutableSet<SessionPartDirectory> = Collections.newSetFromMap(ConcurrentHashMap())

    /**
     * The session parts whose intake started but didn't finish, either because of timeout or thread interruption.
     */
    private val incomplete: MutableMap<SessionPartDirectory, PendingIntake> = ConcurrentHashMap()

    /**
     * Session parts whose unreadable state journal has already been counted in this launch.
     */
    private val countedUnreadParts: MutableSet<SessionPartDirectory> = Collections.newSetFromMap(ConcurrentHashMap())

    /**
     * Session parts whose change-log build failure has already been tracked in this launch.
     */
    private val trackedBuildFailParts: MutableSet<SessionPartDirectory> = Collections.newSetFromMap(ConcurrentHashMap())

    /**
     * Reads every completed session part on disk, returning only once each one has been handed to
     * the [IntakeService] and stored. Never throws.
     */
    fun readPersistedSessionParts(performingResurrection: Boolean = false) {
        if (!configService.config.persistence.multiFileEnabled) {
            deletePersistedSessionParts()
            return
        }
        EmbTrace.trace("mf-read-session-parts") {
            errorHandler.guardSdkCode(SdkErrorType.SessionPartReadFail) {
                val stored = directoryStore.storedDirectories()

                val storedSet = stored.toSet()
                failed.retainAll(storedSet)
                incomplete.keys.retainAll(storedSet)

                val directories = stored
                    .filterNot(writeTracker::isWriting)
                    .sortedWith(SessionPartDirectory.comparator)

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

    private fun deliver(
        directory: SessionPartDirectory,
        isLastPartOfUserSession: Boolean,
        performingResurrection: Boolean,
    ): Boolean {
        val intake = incomplete.remove(directory) ?: run {
            val part = reconstructionService.reconstruct(directory)
            if (part == null) {
                directoryStore.delete(directory)
                return true
            }
            val deliverable = deliverable(
                envelope = part.envelope,
                directory = directory,
                isLastPartOfUserSession = isLastPartOfUserSession,
                performingResurrection = performingResurrection,
                lastWrittenMs = part.lastWrittenMs,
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
                intake.task.cancel(false)
                deleteSessionPartData(directory, "intake timed out on retry")
                true
            } else {
                incomplete[directory] = PendingIntake(
                    task = intake.task,
                    afterStored = intake.afterStored,
                    timedOut = true,
                )
                false
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            incomplete[directory] = intake
            return false
        } catch (_: CancellationException) {
            return false
        }

        runAfterStored(intake, result)

        return when (result) {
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
                    false
                } else {
                    deleteSessionPartData(directory, "failed intake retry failed again")
                    true
                }
            }
        }
    }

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

    private fun deliverable(
        envelope: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        isLastPartOfUserSession: Boolean,
        performingResurrection: Boolean,
        lastWrittenMs: Long?,
    ): Deliverable? {
        if (!configService.isStateV2Active) {
            return deliverableLegacy(envelope, directory, isLastPartOfUserSession, performingResurrection, lastWrittenMs)
        }
        return deliverableV2(envelope, directory, isLastPartOfUserSession, performingResurrection, lastWrittenMs)
    }

    private fun deliverableLegacy(
        envelope: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        isLastPartOfUserSession: Boolean,
        performingResurrection: Boolean,
        lastWrittenMs: Long?,
    ): Deliverable? {
        val recordedProcessIdentifier = envelope.findProcessIdentifier()
        val processIdentifier = recordedProcessIdentifier ?: processIdProvider()
        val isDead = if (recordedProcessIdentifier == null) {
            performingResurrection
        } else {
            recordedProcessIdentifier != processIdProvider()
        }
        return if (isDead) {
            resurrect(envelope, directory, processIdentifier, isLastPartOfUserSession, lastWrittenMs, stateJournal = null)?.let {
                Deliverable(it.envelope, processIdentifier, it.afterStored)
            }
        } else {
            Deliverable(envelope, processIdentifier)
        }
    }

    private fun deliverableV2(
        envelope: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        isLastPartOfUserSession: Boolean,
        performingResurrection: Boolean,
        lastWrittenMs: Long?,
    ): Deliverable? {
        val sessionPartSpan = envelope.getSessionPartSpan()
        val suppressUnreadCount = sessionPartSpan != null &&
            (sessionPartSpan.findPartId().isNullOrEmpty() || sessionPartSpan.startTimeNanos == null)
        val usableJournal = readUsableJournal(directory, suppressUnreadCount)

        if (sessionPartSpan == null) {
            return handleSpanlessPartV2(envelope, directory, performingResurrection, usableJournal)
        }
        return handleSpanPartV2(
            envelope = envelope,
            sessionPartSpan = sessionPartSpan,
            directory = directory,
            isLastPartOfUserSession = isLastPartOfUserSession,
            performingResurrection = performingResurrection,
            lastWrittenMs = lastWrittenMs,
            usableJournal = usableJournal,
            suppressUnreadCount = suppressUnreadCount,
        )
    }

    private fun readUsableJournal(
        directory: SessionPartDirectory,
        suppressUnreadCount: Boolean,
    ): DecodedStateJournal? = when (val result = reconstructionService.readStateJournal(directory)) {
        StateJournalReadResult.Absent -> null
        StateJournalReadResult.Unusable -> {
            if (!suppressUnreadCount) {
                countUnreadOnce(directory)
            }
            null
        }
        is StateJournalReadResult.Read -> {
            if (result.readErrorMidLaterRecord && !suppressUnreadCount) {
                countUnreadOnce(directory)
            }
            result.journal
        }
    }

    private fun handleSpanlessPartV2(
        envelope: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        performingResurrection: Boolean,
        usableJournal: DecodedStateJournal?,
    ): Deliverable? {
        val runningProcessId = processIdProvider()
        val journalProcessId = usableJournal?.open?.processIdentifier?.takeIf { it.isNotEmpty() }
        if (usableJournal != null && journalProcessId != null) {
            if (journalProcessId == runningProcessId) {
                return Deliverable(envelope, runningProcessId)
            }
            errorHandler.guardSdkCode(SdkErrorType.PayloadResurrectionPayloadFail) {
                deadPartResurrector.sendNativeCrashForSpanlessDeadPart(
                    deadPart = envelope,
                    directory = directory,
                    processIdentifier = journalProcessId,
                    stateJournal = usableJournal,
                )
            }
            deleteSessionPartData(directory, "dead session part could not be resurrected")
            return null
        }
        if (!performingResurrection) {
            return Deliverable(envelope, runningProcessId)
        }
        if (usableJournal != null) {
            countUnreadOnce(directory)
        }
        deleteSessionPartData(directory, "dead session part could not be resurrected")
        return null
    }

    @Suppress("LongParameterList")
    private fun handleSpanPartV2(
        envelope: Envelope<SessionPartPayload>,
        sessionPartSpan: Span,
        directory: SessionPartDirectory,
        isLastPartOfUserSession: Boolean,
        performingResurrection: Boolean,
        lastWrittenMs: Long?,
        usableJournal: DecodedStateJournal?,
        suppressUnreadCount: Boolean,
    ): Deliverable? {
        val runningProcessId = processIdProvider()
        val spanProcessId = sessionPartSpan.attributes?.findAttributeValue(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER)
            ?.takeIf { it.isNotEmpty() }
        val journalProcessId = usableJournal?.open?.processIdentifier?.takeIf { it.isNotEmpty() }
        val resolvedProcessId = spanProcessId ?: journalProcessId
        val isDead = if (resolvedProcessId == null) performingResurrection else resolvedProcessId != runningProcessId

        if (!isDead) {
            val out = maybeAttachChangeLog(envelope, usableJournal, suppressUnreadCount, directory)
            return Deliverable(out, resolvedProcessId ?: runningProcessId)
        }

        if (usableJournal != null && hasTwoDistinctSessionSpans(envelope)) {
            errorHandler.guardSdkCode(SdkErrorType.PayloadResurrectionPayloadFail) {
                deadPartResurrector.sendNativeCrashForTwoSpanDeadPart(
                    deadPart = envelope,
                    completedSessionSpan = sessionPartSpan,
                    processIdentifier = resolvedProcessId,
                    stateJournal = usableJournal,
                )
            }
            deleteSessionPartData(directory, "dead session part could not be resurrected")
            return null
        }

        val resurrected = resurrect(
            deadPart = envelope,
            directory = directory,
            processIdentifier = resolvedProcessId,
            isLastPartOfUserSession = isLastPartOfUserSession,
            lastWrittenMs = lastWrittenMs,
            stateJournal = usableJournal,
        ) ?: return null
        val out = maybeAttachChangeLog(resurrected.envelope, usableJournal, suppressUnreadCount, directory)
        return Deliverable(out, resolvedProcessId ?: runningProcessId, resurrected.afterStored)
    }

    private fun maybeAttachChangeLog(
        envelope: Envelope<SessionPartPayload>,
        usableJournal: DecodedStateJournal?,
        suppressUnreadCount: Boolean,
        directory: SessionPartDirectory,
    ): Envelope<SessionPartPayload> = if (usableJournal != null && !suppressUnreadCount) {
        attachChangeLogSpan(envelope, usableJournal, directory)
    } else {
        envelope
    }

    private fun hasTwoDistinctSessionSpans(envelope: Envelope<SessionPartPayload>): Boolean {
        val completed = envelope.data.spans?.filter { it.hasEmbraceAttribute(EmbType.Ux.Session) }.orEmpty()
        val snapshots = envelope.data.spanSnapshots?.filter { it.hasEmbraceAttribute(EmbType.Ux.Session) }.orEmpty()
        return completed.size == 1 && snapshots.size == 1 && completed[0].spanId != snapshots[0].spanId
    }

    private fun attachChangeLogSpan(
        envelope: Envelope<SessionPartPayload>,
        journal: DecodedStateJournal,
        directory: SessionPartDirectory,
    ): Envelope<SessionPartPayload> {
        val sessionPartSpan = envelope.getSessionPartSpan() ?: return envelope
        if (sessionPartSpan.findPartId().isNullOrEmpty() || sessionPartSpan.startTimeNanos == null) {
            return envelope
        }
        val changeLogSpan = try {
            changeLogSpanBuilder(journal, sessionPartSpan)
        } catch (exc: Throwable) {
            countUnreadOnce(directory)
            if (trackedBuildFailParts.add(directory)) {
                errorHandler.trackSdkError(SdkErrorType.StateChangeLogBuildFail, exc)
            }
            return envelope
        } ?: return envelope

        return envelope.copy(
            data = envelope.data.copy(
                spans = envelope.data.spans.orEmpty() + changeLogSpan,
            ),
        )
    }

    private fun countUnreadOnce(directory: SessionPartDirectory) {
        if (countedUnreadParts.add(directory)) {
            telemetryService?.trackAppliedLimit(StateV2Constants.LIMIT_JOURNAL_UNREAD, AppliedLimitType.DROP)
        }
    }

    private fun resurrect(
        deadPart: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        processIdentifier: String?,
        isLastPartOfUserSession: Boolean,
        lastWrittenMs: Long?,
        stateJournal: DecodedStateJournal?,
    ): MultiFileDeadPartResurrector.ResurrectedPart? {
        val resurrected = errorHandler.guardSdkCode(SdkErrorType.PayloadResurrectionPayloadFail, null) {
            deadPartResurrector.resurrect(
                deadPart = deadPart,
                directory = directory,
                processIdentifier = processIdentifier,
                isLastPartOfUserSession = isLastPartOfUserSession,
                lastWrittenMs = lastWrittenMs,
                stateJournal = stateJournal,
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

    private fun Span.findPartId(): String? =
        attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID)

    private class PendingIntake(
        val task: Future<IntakeResult>,
        val afterStored: () -> Unit,
        val timedOut: Boolean = false,
    )

    private class Deliverable(
        val envelope: Envelope<SessionPartPayload>,
        val processIdentifier: String,
        val afterStored: () -> Unit = {},
    )

    private companion object {
        private const val INTAKE_TIMEOUT_MS = 5_000L
    }
}
