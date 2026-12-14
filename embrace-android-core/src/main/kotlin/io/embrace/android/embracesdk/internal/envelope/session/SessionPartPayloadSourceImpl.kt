package io.embrace.android.embracesdk.internal.envelope.session

import io.embrace.android.embracesdk.internal.arch.schema.AppTerminationCause
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateTracker
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.orchestrator.SessionPartSnapshotType
import io.embrace.android.embracesdk.internal.spans.CurrentSessionPartSpan

internal class SessionPartPayloadSourceImpl(
    private val symbolMap: Map<String, String>?,
    private val currentSessionPartSpan: CurrentSessionPartSpan,
    private val spanRepository: SpanRepository,
    private val otelPayloadMapper: OtelPayloadMapper?,
    private val processStateTracker: ProcessStateTracker,
    private val clock: Clock,
    private val errorHandler: ErrorHandler,
) : SessionPartPayloadSource {

    override fun getSessionPartPayload(
        endType: SessionPartSnapshotType,
        startNewSession: Boolean,
        crashId: String?,
    ): SessionPartPayload = collectSessionPart(endType, startNewSession, crashId, buildSnapshots = true)

    override fun endSessionPart(
        endType: SessionPartSnapshotType,
        startNewSession: Boolean,
        crashId: String?,
    ) {
        collectSessionPart(endType, startNewSession, crashId, buildSnapshots = false)
    }

    /**
     * Ends the session part, collecting its telemetry into a [SessionPartPayload].
     */
    private fun collectSessionPart(
        endType: SessionPartSnapshotType,
        startNewSession: Boolean,
        crashId: String?,
        buildSnapshots: Boolean,
    ): SessionPartPayload {
        val isCacheAttempt = endType == SessionPartSnapshotType.PeriodicCache
        val includeSnapshots = endType != SessionPartSnapshotType.JvmCrash

        // When a session part actually ends (not a periodic cache snapshot, which the dedicated
        // background sweep already covers), fail any in-flight spans that have exceeded their
        // timeout before the session part is finalized, regardless of app state.
        if (!isCacheAttempt) {
            spanRepository.stopTimedOutSpans(clock.now())
        }

        if (!endType.forceQuit && processStateTracker.getAppState() == ProcessState.Background) {
            spanRepository.autoTerminateEmbraceSpans(clock.now())
        }

        // Snapshots should only be included if the process is expected to last beyond the current user session
        val snapshots: List<Span>? = when {
            !buildSnapshots -> null
            includeSnapshots -> retrieveSpanSnapshots(isCacheAttempt)
            else -> emptyList()
        }

        // Ensure the span retrieving is last as that potentially ends the session part span, which effectively ends the user session.
        // Its result goes unused when no payload is wanted, but its side effects - recording pending telemetry, stopping the session
        // part span and draining the completed spans - are required either way.
        val spans: List<Span>? = retrieveSpanData(isCacheAttempt, startNewSession, crashId)

        return SessionPartPayload(
            spans = spans,
            spanSnapshots = snapshots,
            sharedLibSymbolMapping = symbolMap,
        )
    }

    private fun retrieveSpanData(
        isCacheAttempt: Boolean,
        startNewSession: Boolean,
        crashId: String?,
    ): List<Span>? = errorHandler.guardSdkCode(SdkErrorType.SafeDataCaptureFail, null) {
        when {
            !isCacheAttempt -> {
                val appTerminationCause = when {
                    crashId != null -> AppTerminationCause.Crash
                    else -> null
                }
                // guarded on its own so a failing mapper cannot stop the part ending or drop its spans
                errorHandler.guardSdkCode(SdkErrorType.SafeDataCaptureFail) {
                    otelPayloadMapper?.record()
                }
                currentSessionPartSpan.endSession(
                    startNewSession = startNewSession,
                    appTerminationCause = appTerminationCause,
                )
            }

            else -> {
                val completedSpans = spanRepository.completedOtelSpans()
                val mapperSpans = errorHandler.guardSdkCode(SdkErrorType.SafeDataCaptureFail, emptyList()) {
                    otelPayloadMapper?.snapshotSpans() ?: emptyList()
                }
                // skip the copy when there is nothing to add, as a failed mapper may mean memory is short
                if (mapperSpans.isEmpty()) completedSpans else completedSpans + mapperSpans
            }
        }
    }

    private fun retrieveSpanSnapshots(isCacheAttempt: Boolean) =
        errorHandler.guardSdkCode(SdkErrorType.SafeDataCaptureFail, null) {
            // Only snapshot session part spans if we are caching an in-progress session payload
            spanRepository.getActiveEmbraceSpans()
                .filter { isCacheAttempt || !it.hasEmbraceAttribute(EmbType.Ux.Session) }
                .mapNotNull { span -> errorHandler.guardSdkCode(SdkErrorType.SafeDataCaptureFail, null) { span.snapshot() } }
        }
}
