package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashService
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.state.PartStateJournal
import io.embrace.android.embracesdk.internal.utils.Provider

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
 */
class MultiFileDeadPartResurrector(
    private val resurrector: SessionPartResurrector,
    private val nativeCrashServiceProvider: Provider<NativeCrashService?>,
    private val restoreDecisionProvider: Provider<UserSessionRestoreDecision?>,
) {

    /**
     * Returns what [deadPart] should be delivered as, or null if it does not hold exactly one
     * session part span. [processIdentifier] is the process that persisted it, or null if that is not
     * known, and [isLastPartOfUserSession] is whether no later part of the same user session is on disk.
     * [lastWrittenMs] is the last time the part's files were written, if they record it.
     * [stateJournal] is what the part's journal of state changes gave, or null where state is not journaled.
     */
    fun resurrect(
        deadPart: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        processIdentifier: String?,
        isLastPartOfUserSession: Boolean,
        lastWrittenMs: Long?,
        stateJournal: PartStateJournal?,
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
            // assembly failed, so the whole part directory goes, journal included. A journal that was read is the
            // crash's only source of the state the process left, so the crash is sent now, and not later as one
            // with no session
            if (stateJournal?.wasRead == true) {
                sendNativeCrash?.invoke()
            }
            return null
        }
        return ResurrectedPart(envelope) { sendNativeCrash?.invoke() }
    }

    /**
     * Sends the native crash recorded for [deadPart], a dead part that holds no session part span and so is not
     * delivered. Crash lookup uses the part id parsed from the directory name; a blank id matches nothing.
     */
    fun sendCrashOfPartWithNoSpan(
        deadPart: Envelope<SessionPartPayload>,
        directory: SessionPartDirectory,
        stateJournal: PartStateJournal,
    ) {
        val nativeCrashService = nativeCrashServiceProvider() ?: return
        val sessionPartId = directory.sessionPartId.takeIf(String::isNotEmpty) ?: return
        val nativeCrash = nativeCrashService.getNativeCrashes().firstOrNull { it.sessionPartId == sessionPartId } ?: return
        resurrector.sendCrashOfPartWithNoSpan(
            deadPart = deadPart,
            sessionPartId = sessionPartId,
            userSessionId = directory.userSessionId,
            stateJournal = stateJournal,
            nativeCrashService = nativeCrashService,
            nativeCrash = nativeCrash,
        )
        nativeCrashService.deleteNativeCrash(nativeCrash)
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
