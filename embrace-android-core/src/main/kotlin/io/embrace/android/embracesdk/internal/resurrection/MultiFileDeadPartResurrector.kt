@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.delivery.storage.CachedLogEnvelopeStore
import io.embrace.android.embracesdk.internal.delivery.storage.CachedLogEnvelopeStore.Companion.createNativeCrashEnvelopeMetadata
import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashService
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValues
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision
import io.embrace.android.embracesdk.internal.session.getUserSessionProperties
import io.embrace.android.embracesdk.internal.session.persistence.DecodedStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv

/**
 * Resurrects a dead session part's data persisted in multi-file mode by turning it into a complete
 * session part payload file that can be taken in by the intake service.
 *
 * A native crash recorded for a resurrected part is attached to it straight away, but only sent and
 * deleted once the part has been successfully stored by the intake service. A part that is not
 * stored can then be retried without any of the associated data being prematurely deleted.
 */
class MultiFileDeadPartResurrector(
    private val resurrector: SessionPartResurrector,
    private val nativeCrashServiceProvider: Provider<NativeCrashService?>,
    private val restoreDecisionProvider: Provider<UserSessionRestoreDecision?>,
    private val cachedLogEnvelopeStore: CachedLogEnvelopeStore? = null,
) {

    /**
     * Returns what [deadPart] should be delivered as, or null if it does not hold exactly one
     * session part span. [processIdentifier] is the process that persisted it (or null if unknown),
     * and [isLastPartOfUserSession] is whether no later part of the same user session is on disk.
     * [lastWrittenMs] is the last time the part's files were written, if they record it.
     */
    fun resurrect(
        deadPart: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        processIdentifier: String?,
        isLastPartOfUserSession: Boolean,
        lastWrittenMs: Long?,
        stateJournal: DecodedStateJournal? = null,
    ): ResurrectedPart? {
        val restoreDecision = restoreDecisionProvider()?.takeIf { it.userSessionId == directory.userSessionId }
        val terminationReason = if (isLastPartOfUserSession) {
            (restoreDecision as? UserSessionRestoreDecision.Terminated)?.reason
        } else {
            null
        }
        val nativeCrashService = nativeCrashServiceProvider()
        var sendNativeCrash: (() -> Unit)? = null
        val envelope = resurrector.resurrect(
            deadPart = deadPart,
            processIdentifier = processIdentifier,
            nativeCrashService = nativeCrashService,
            nativeCrashProvider = { sessionPartId ->
                if (sessionPartId.isEmpty()) {
                    null
                } else {
                    nativeCrashService?.getNativeCrashes()?.firstOrNull {
                        it.sessionPartId.isNotEmpty() && it.sessionPartId == sessionPartId
                    }
                }
            },
            onNativeCrashProcessed = { nativeCrash -> nativeCrashService?.deleteNativeCrash(nativeCrash) },
            userSessionTerminationReason = terminationReason,
            isBackgroundOnly = restoreDecision?.backgroundOnly == true,
            lastWrittenMs = lastWrittenMs,
            stateJournal = stateJournal,
            sendNativeCrash = { send -> sendNativeCrash = send },
        ) ?: return null
        return ResurrectedPart(envelope) { sendNativeCrash?.invoke() }
    }

    /**
     * Sends and deletes a matching native crash for a dead part that has no session part span, using
     * the folder IDs, the process identifier from [stateJournal]'s opening record, and the journal's
     * state stamp.
     */
    fun sendNativeCrashForSpanlessDeadPart(
        deadPart: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        processIdentifier: String,
        stateJournal: DecodedStateJournal,
    ) {
        val nativeCrashService = nativeCrashServiceProvider() ?: return
        val partId = directory.sessionPartId
        if (partId.isEmpty()) {
            return
        }
        val crash = nativeCrashService.getNativeCrashes()
            .firstOrNull { it.sessionPartId.isNotEmpty() && it.sessionPartId == partId }
            ?: return
        cachedLogEnvelopeStore?.create(
            storedTelemetryMetadata = createNativeCrashEnvelopeMetadata(
                sessionPartId = partId,
                processIdentifier = processIdentifier,
                userSessionId = directory.userSessionId,
            ),
            resource = deadPart.resource ?: EnvelopeResource(),
            metadata = deadPart.metadata ?: EnvelopeMetadata(),
        )
        nativeCrashService.sendNativeCrash(
            nativeCrash = crash,
            userSessionProperties = emptyMap(),
            metadata = mapOf(
                EmbSessionAttributes.EMB_SESSION_PART_ID to partId,
                EmbSessionAttributes.EMB_USER_SESSION_ID to directory.userSessionId,
                EmbSessionAttributes.EMB_PROCESS_IDENTIFIER to processIdentifier,
                EmbSessionAttributes.EMB_STATE to ProcessState.BACKGROUND.description,
            ),
            deadProcessState = stateJournal.toDeadProcessStateStamp(),
        )
        nativeCrashService.deleteNativeCrash(crash)
    }

    /**
     * Sends and deletes a matching native crash for a dead part that holds both a completed and a
     * distinct in-progress session part span, using the completed span's attributes and [stateJournal].
     */
    fun sendNativeCrashForTwoSpanDeadPart(
        deadPart: Envelope<SessionPartPayload>,
        completedSessionSpan: Span,
        processIdentifier: String?,
        stateJournal: DecodedStateJournal,
    ) {
        val nativeCrashService = nativeCrashServiceProvider() ?: return
        val sessionPartId = completedSessionSpan.attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID)
            ?.takeIf { it.isNotEmpty() }
            ?: return
        val crash = nativeCrashService.getNativeCrashes()
            .firstOrNull { it.sessionPartId.isNotEmpty() && it.sessionPartId == sessionPartId }
            ?: return
        cachedLogEnvelopeStore?.create(
            storedTelemetryMetadata = createNativeCrashEnvelopeMetadata(
                sessionPartId = sessionPartId,
                processIdentifier = processIdentifier,
                userSessionId = crash.userSessionId,
            ),
            resource = deadPart.resource ?: EnvelopeResource(),
            metadata = deadPart.metadata ?: EnvelopeMetadata(),
        )
        nativeCrashService.sendNativeCrash(
            nativeCrash = crash,
            userSessionProperties = deadPart.getUserSessionProperties(),
            metadata = buildMap {
                processIdentifier?.let { put(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, it) }
                completedSessionSpan.attributes?.findAttributeValues(
                    setOf(
                        EmbSessionAttributes.EMB_STATE,
                        EmbCommonAttributes.EMB_EXPERIMENTS,
                    ),
                )?.let(::putAll)
            },
            deadProcessState = stateJournal.toDeadProcessStateStamp(),
        )
        nativeCrashService.deleteNativeCrash(crash)
    }

    /**
     * A resurrected session part: the [envelope] to deliver, and the work to do once it has been
     * stored, which sends and deletes its native crash.
     */
    class ResurrectedPart(
        val envelope: Envelope<SessionPartPayload>,
        val afterStored: () -> Unit,
    )
}
