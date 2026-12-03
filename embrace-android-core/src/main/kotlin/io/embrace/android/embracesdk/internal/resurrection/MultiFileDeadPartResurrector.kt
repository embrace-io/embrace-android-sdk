package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashService
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalContents
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes

/**
 * Resurrects a dead session part's data persisted in multi-file mode by turning it into a complete
 * session part payload file that can be taken in by the intake service.
 *
 * A native crash recorded for a resurrected part is attached to it straight away, but only sent and
 * deleted once the part has been successfully stored by the intake service. A part that is not
 * stored can then be retried without any of the associated data being prematurely deleted.
 *
 * The resurrection itself is done by [SessionPartResurrector]; this works out what it needs for one
 * part at a time, as [PayloadResurrectionServiceImpl] does across every cached payload at launch.
 * Only single-file mode caches session payloads, so once that mode is removed, these can be merged.
 *
 * With [readsStateJournals] set, a part that cannot be resurrected for want of one session span still sends its native
 * crash here, stamped from its usable journal, because the caller deletes the part and the journal along with it. With no
 * usable journal, its crash is left for the pass that sends crashes with no session part.
 */
class MultiFileDeadPartResurrector(
    private val resurrector: SessionPartResurrector,
    private val nativeCrashServiceProvider: Provider<NativeCrashService?>,
    private val restoreDecisionProvider: Provider<UserSessionRestoreDecision?>,
    private val readsStateJournals: Boolean = false,
) {

    /**
     * Returns what [deadPart] should be delivered as, or null if it does not hold exactly one
     * session part span. [processIdentifier] is the process that persisted it, and
     * [isLastPartOfUserSession] is whether no later part of the same user session is on disk.
     * [lastWrittenMs] is the last time the part's files were written, if they record it. [stateJournal] is what
     * the part's state journal held, where it could be used.
     */
    fun resurrect(
        deadPart: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        processIdentifier: String,
        isLastPartOfUserSession: Boolean,
        lastWrittenMs: Long?,
        stateJournal: StateJournalContents? = null,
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
                nativeCrashService?.getNativeCrashes()?.firstOrNull { it.sessionPartId == sessionPartId }
            },
            onNativeCrashProcessed = { nativeCrash -> nativeCrashService?.deleteNativeCrash(nativeCrash) },
            userSessionTerminationReason = terminationReason,
            isBackgroundOnly = restoreDecision?.backgroundOnly == true,
            lastWrittenMs = lastWrittenMs,
            sendNativeCrash = { send -> sendNativeCrash = send },
            stateJournal = stateJournal,
        )
        if (envelope == null) {
            if (readsStateJournals && nativeCrashService != null && stateJournal != null) {
                sendCrashOfUnresurrectablePart(nativeCrashService, deadPart, directory, processIdentifier, stateJournal)
            }
            return null
        }
        return ResurrectedPart(envelope) { sendNativeCrash?.invoke() }
    }

    /**
     * A part with no session span is named by its folder. One whose session span is found, though it could not be
     * resurrected, holds a completed session span beside one still in progress: the completed one names it, and gives the
     * crash its attributes.
     */
    private fun sendCrashOfUnresurrectablePart(
        nativeCrashService: NativeCrashService,
        deadPart: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        processIdentifier: String,
        stateJournal: StateJournalContents,
    ) {
        val sessionPartSpan = deadPart.getSessionPartSpan()
        // a journal whose opening names no process tells nothing of whose part this is, so its crash goes as one with no session
        if (sessionPartSpan == null && stateJournal.opening.processIdentifier.isEmpty()) {
            return
        }
        val sessionPartId = if (sessionPartSpan == null) {
            directory.sessionPartId
        } else {
            sessionPartSpan.attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID) ?: return
        }
        val crash = nativeCrashService.getNativeCrashes().firstOrNull { it.sessionPartId == sessionPartId } ?: return
        if (sessionPartSpan == null) {
            resurrector.sendNativeCrashWithoutSpan(nativeCrashService, crash, directory, deadPart, stateJournal)
        } else {
            resurrector.sendNativeCrash(nativeCrashService, crash, sessionPartId, deadPart, processIdentifier, stateJournal)
        }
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
