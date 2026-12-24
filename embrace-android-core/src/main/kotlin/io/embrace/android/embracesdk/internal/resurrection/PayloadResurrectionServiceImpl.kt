@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeResult
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeService
import io.embrace.android.embracesdk.internal.delivery.storage.CachedLogEnvelopeStore
import io.embrace.android.embracesdk.internal.delivery.storage.CachedLogEnvelopeStore.Companion.createNativeCrashEnvelopeMetadata
import io.embrace.android.embracesdk.internal.delivery.storage.PayloadStorageService
import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashService
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.logging.guardSdkCodeEach
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision
import io.embrace.android.embracesdk.internal.utils.BoundedInputStream
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.zip.GZIPInputStream

internal class PayloadResurrectionServiceImpl(
    private val intakeService: IntakeService,
    private val payloadStorageService: PayloadStorageService,
    private val cacheStorageService: PayloadStorageService,
    private val cachedLogEnvelopeStore: CachedLogEnvelopeStore,
    private val errorHandler: ErrorHandler,
    private val serializer: PlatformSerializer,
    private val maxPayloadBytes: Long = MAX_CACHED_PAYLOAD_BYTES,
    private val maxDecompressedPayloadBytes: Long = MAX_DECOMPRESSED_PAYLOAD_BYTES,
) : PayloadResurrectionService {

    private val resurrector = SessionPartResurrector(cachedLogEnvelopeStore)

    private val completionListeners = CopyOnWriteArrayList<() -> Unit>()

    override fun addResurrectionCompleteListener(listener: () -> Unit) {
        completionListeners.add(listener)
    }

    override fun resurrectOldPayloads(
        nativeCrashServiceProvider: Provider<NativeCrashService?>,
        userSessionRestoreDecisionProvider: Provider<UserSessionRestoreDecision?>,
        pendingSessionPartIdsProvider: Provider<Set<String>>,
    ): ResurrectionOutcome {
        // a pass that fails partway is complete, so that the failure can't hold up delivery for the rest of the process
        val outcome = EmbTrace.trace("resurrect-payloads") {
            errorHandler.guardSdkCode(SdkErrorType.PayloadResurrectionFail, ResurrectionOutcome.Complete) {
                processTombstones(nativeCrashServiceProvider, userSessionRestoreDecisionProvider(), pendingSessionPartIdsProvider)
            }
        }
        if (outcome == ResurrectionOutcome.Complete) {
            errorHandler.guardSdkCodeEach(SdkErrorType.PayloadResurrectionFail, completionListeners) { listener -> listener() }
        }
        return outcome
    }

    private fun processTombstones(
        nativeCrashServiceProvider: Provider<NativeCrashService?>,
        restoreDecision: UserSessionRestoreDecision?,
        pendingSessionPartIdsProvider: Provider<Set<String>>,
    ): ResurrectionOutcome {
        val nativeCrashService = nativeCrashServiceProvider()
        val undeliveredPayloads = cacheStorageService.getUndeliveredPayloads()
        val nonCrashPayloads = undeliveredPayloads.filterNot { it.isCrashEnvelope() }
        val (payloadsToResurrect, redundantPayloads) = dedupeSessionPayloads(nonCrashPayloads)
        val nativeCrashes = nativeCrashService?.getNativeCrashes()?.associateBy { it.sessionPartId } ?: emptyMap()
        val processedCrashes = mutableSetOf<NativeCrashData>()

        // delete duplicate cached payloads as the surviving copy has already been stored in payloadStorageService
        redundantPayloads.forEach { cacheStorageService.delete(it) }

        // Only a terminated session has a final part to stamp
        val terminatedUserSession = restoreDecision as? UserSessionRestoreDecision.Terminated
        val lastPartForTerminatedUserSession = if (terminatedUserSession != null) {
            lastSessionPartForUserSession(payloadsToResurrect, terminatedUserSession.userSessionId)
        } else {
            null
        }
        payloadsToResurrect.forEach { payload ->
            val userSessionTerminationReason = if (lastPartForTerminatedUserSession != null) {
                terminatedUserSession?.reason?.takeIf { payload == lastPartForTerminatedUserSession }
            } else {
                null
            }

            // a payload that fails to resurrect is handled: it is deleted below
            val intake = errorHandler.guardSdkCode(SdkErrorType.PayloadResurrectionPayloadFail, PayloadIntake.Handled) {
                payload.processUndeliveredPayload(
                    nativeCrashService = nativeCrashService,
                    nativeCrashProvider = nativeCrashes::get,
                    postNativeCrashProcessingCallback = processedCrashes::add,
                    userSessionTerminationReason = userSessionTerminationReason,
                    isBackgroundOnly = restoreDecision?.takeIf { it.userSessionId == payload.userSessionId }?.backgroundOnly == true,
                )
            }

            // The intake refuses payloads only once the SDK is shutting down, after a crash or when it is disabled or closed. This
            // payload, the ones after it, the native crashes, whose logs would be refused too, and the cached crash envelope are
            // left on disk for the next launch to resurrect before it sends anything newer.
            if (intake == PayloadIntake.Refused) {
                return ResurrectionOutcome.Interrupted
            }

            // Delete every processed. If there's a failure resurrecting a particular payload, assume it is not recoverable
            // and log the instance so we know it happened.
            cacheStorageService.delete(payload)
        }

        if (nativeCrashService != null) {
            processNativeCrashes(
                nativeCrashes = nativeCrashes,
                processedCrashes = processedCrashes,
                pendingSessionPartIds = pendingSessionPartIdsProvider(),
                undeliveredPayloads = undeliveredPayloads,
                nativeCrashService = nativeCrashService,
            )
        }

        undeliveredPayloads.filter { it.isCrashEnvelope() }.forEach { crashEnvelopeMetadata ->
            cacheStorageService.delete(crashEnvelopeMetadata)
        }
        cachedLogEnvelopeStore.clear()
        return ResurrectionOutcome.Complete
    }

    private fun processNativeCrashes(
        nativeCrashes: Map<String, NativeCrashData>,
        processedCrashes: MutableSet<NativeCrashData>,
        pendingSessionPartIds: Set<String>,
        undeliveredPayloads: List<StoredTelemetryMetadata>,
        nativeCrashService: NativeCrashService,
    ) {
        // We assume that there can ever only be one sessionless native crash, and an SDK error is logged if that
        // assumption is not true, as we currently don't store enough metadata in the native crash to determine which
        // app instance it came from if it isn't associated with a session. So it is sent with the newest cached crash
        // envelope of the process whose cached crash envelope is the oldest.
        //
        // This assumption would be incorrect if a native crash happens during startup, before a session is created,
        // and before the payload resurrection phase of the SDK startup has completed. This seems pretty rare.
        //
        // Solving this requires the persistence of the processIdentifier, and we will only do this if this
        // proves to be a problem in production.
        // A crash of a session part still on disk is the session part reader's to attach when it
        // resurrects that part, so it is neither sent here nor deleted.
        val (pendingCrashes, unpendingCrashes) = nativeCrashes.values.partition { it.sessionPartId in pendingSessionPartIds }
        val sessionlessNativeCrashes = unpendingCrashes.filterNot { processedCrashes.contains(it) }
        if (sessionlessNativeCrashes.isNotEmpty()) {
            // a process that dies between storing a new empty crash envelope and deleting the one it replaces leaves both,
            // and the newer one holds its later metadata
            val crashEnvelopes = undeliveredPayloads.filter { it.isCrashEnvelope() }
            val crashProcessIdentifier = crashEnvelopes.minByOrNull { it.timestamp }?.processIdentifier
            val cachedCrashEnvelopeMetadata = crashEnvelopes
                .filter { it.processIdentifier == crashProcessIdentifier }
                .maxByOrNull { it.timestamp }
            val cachedCrashEnvelope = cachedCrashEnvelopeMetadata
                ?.let { metadata ->
                    errorHandler.guardSdkCode(SdkErrorType.PayloadResurrectionPayloadFail, null) {
                        metadata.loadDecompressedPayload()?.let { payloadStream ->
                            serializer.fromJson(payloadStream, Envelope.serializer(LogPayload.serializer()))
                        }
                    }
                }
                ?.also {
                    errorHandler.guardSdkCode(SdkErrorType.PayloadResurrectionPayloadFail) {
                        cacheStorageService.delete(cachedCrashEnvelopeMetadata)
                    }
                }
            val resource = cachedCrashEnvelope?.resource
            val metadata = cachedCrashEnvelope?.metadata
            sessionlessNativeCrashes.forEach { nativeCrash ->
                if (resource != null && metadata != null) {
                    cachedLogEnvelopeStore.create(
                        storedTelemetryMetadata = createNativeCrashEnvelopeMetadata(
                            sessionPartId = nativeCrash.sessionPartId,
                            userSessionId = nativeCrash.userSessionId,
                        ),
                        resource = resource,
                        metadata = metadata,
                    )
                }
                nativeCrashService.sendNativeCrash(
                    nativeCrash = nativeCrash,
                    userSessionProperties = emptyMap(),
                    metadata = mapOf(
                        EmbSessionAttributes.EMB_STATE to ProcessState.Background.description,
                    ),
                )
            }
            if (sessionlessNativeCrashes.size > 1) {
                errorHandler.trackSdkError(
                    type = SdkErrorType.NativeCrashResurrectionError,
                    throwable = IllegalStateException("Multiple sessionless native crashes found."),
                )
            }
        }
        if (pendingCrashes.isEmpty()) {
            nativeCrashService.deleteAllNativeCrashes()
        } else {
            // keep the pending crashes; a crash file that failed to load is cleared by a later launch
            // that has no pending crash
            unpendingCrashes.forEach(nativeCrashService::deleteNativeCrash)
        }
    }

    private fun StoredTelemetryMetadata.isCrashEnvelope() = envelopeType == SupportedEnvelopeType.Crash

    /**
     * The last session part of the user session with ID [terminatedUserSessionId] among the resurrected payloads, or null if there is
     * no session part from this terminated user session.
     */
    private fun lastSessionPartForUserSession(
        payloads: List<StoredTelemetryMetadata>,
        terminatedUserSessionId: String,
    ): StoredTelemetryMetadata? = terminatedUserSessionId.let {
        payloads
            .filter { payload -> payload.envelopeType == SupportedEnvelopeType.Session && payload.userSessionId == terminatedUserSessionId }
            .maxByOrNull { payload -> payload.timestamp }
    }

    /**
     * Splits payloads into two collections: one that should be resurrected, and another that should be
     * discarded.
     *
     * Cached session payloads can be redundant either when another cached payload has the same session
     * ID, or when the session ID is matched by a complete payload in [payloadStorageService].
     *
     * Non-SESSION payloads bypass the dedupe checks.
     */
    private fun dedupeSessionPayloads(
        candidates: List<StoredTelemetryMetadata>,
    ): Pair<List<StoredTelemetryMetadata>, List<StoredTelemetryMetadata>> {
        val alreadyDeliverable: Set<SessionKey> = payloadStorageService.getPayloadsByPriority()
            .filter { it.isSessionEnvelope() }
            .mapTo(mutableSetOf()) { it.sessionKey() }

        // For each session key in the cache, find the latest timestamp — that's the winner.
        val latestTimestampPerKey = mutableMapOf<SessionKey, Long>()
        candidates.filter { it.isSessionEnvelope() }.forEach { meta ->
            val key = meta.sessionKey()
            val current = latestTimestampPerKey[key]
            if (current == null || meta.timestamp > current) {
                latestTimestampPerKey[key] = meta.timestamp
            }
        }

        val deliverables = mutableListOf<StoredTelemetryMetadata>()
        val redundant = mutableListOf<StoredTelemetryMetadata>()
        val emittedKeys = mutableSetOf<SessionKey>()

        candidates.forEach { meta ->
            val key = meta.sessionKey()
            when {
                !meta.isSessionEnvelope() -> deliverables += meta
                key in alreadyDeliverable -> redundant += meta
                key !in emittedKeys && meta.timestamp == latestTimestampPerKey[key] -> {
                    deliverables += meta
                    emittedKeys += key
                }

                else -> redundant += meta
            }
        }
        return deliverables to redundant
    }

    private fun StoredTelemetryMetadata.isSessionEnvelope() = envelopeType == SupportedEnvelopeType.Session

    private fun StoredTelemetryMetadata.sessionKey() = SessionKey(userSessionId, sessionPartId)

    private data class SessionKey(val userSessionId: String, val sessionPartId: String)

    /**
     * Resurrects the payload and hands it to the intake, returning what the intake did with it.
     */
    private fun StoredTelemetryMetadata.processUndeliveredPayload(
        nativeCrashService: NativeCrashService?,
        nativeCrashProvider: (String) -> NativeCrashData?,
        postNativeCrashProcessingCallback: (NativeCrashData) -> Unit,
        userSessionTerminationReason: String?,
        isBackgroundOnly: Boolean,
    ): PayloadIntake {
        val resurrectedPayload = when (envelopeType) {
            SupportedEnvelopeType.Session -> {
                loadDecompressedPayload()?.let { payloadStream ->
                    val deadPart = EmbTrace.trace("payload-json-deserialize") {
                        serializer.fromJson(payloadStream, Envelope.serializer(SessionPartPayload.serializer()))
                    }
                    resurrector.resurrect(
                        deadPart = deadPart,
                        processIdentifier = processIdentifier,
                        nativeCrashService = nativeCrashService,
                        nativeCrashProvider = nativeCrashProvider,
                        onNativeCrashProcessed = postNativeCrashProcessingCallback,
                        userSessionTerminationReason = userSessionTerminationReason,
                        isBackgroundOnly = isBackgroundOnly,
                        lastWrittenMs = timestamp,
                    ) ?: throw IllegalArgumentException(
                        "Session resurrection failed. Payload does not contain exactly one session part span.",
                    )
                }
            }

            else -> null
        }

        if (resurrectedPayload == null) {
            return PayloadIntake.Handled
        }

        // Synchronously provide the payload to the IntakeService, blocking on the returned Future
        val task = intakeService.take(
            intake = resurrectedPayload,
            metadata = copy(complete = true),
            staleEntry = this,
        )
        return errorHandler.guardSdkCode(SdkErrorType.IntakeFail, PayloadIntake.Handled) {
            try {
                when (task.get(5, TimeUnit.SECONDS)) {
                    IntakeResult.NotAttempted -> PayloadIntake.Refused
                    else -> PayloadIntake.Handled
                }
            } catch (_: CancellationException) {
                PayloadIntake.Refused
            } catch (_: TimeoutException) {
                PayloadIntake.Handled
            }
        }
    }

    /**
     * Opens the cached payload for reading, or returns null if it is not on disk. Throws [IOException] if
     * the file is larger than [maxPayloadBytes] or does not hold a valid gzip header, and the returned stream
     * throws it once more than [maxDecompressedPayloadBytes] are read, so that callers track the corrupt
     * payload as [SdkErrorType.PayloadResurrectionPayloadFail]. A size that can't be read isn't taken as
     * oversized: if storage is failing, reading the payload fails too.
     */
    private fun StoredTelemetryMetadata.loadDecompressedPayload(): InputStream? {
        val sizeBytes = cacheStorageService.payloadSizeBytes(this)
        if (sizeBytes != null && sizeBytes > maxPayloadBytes) {
            throw IOException(OVERSIZED_PAYLOAD_MSG)
        }
        return cacheStorageService.loadPayloadAsStream(this)?.let {
            try {
                BoundedInputStream(GZIPInputStream(it), maxDecompressedPayloadBytes, OVERSIZED_DECOMPRESSED_PAYLOAD_MSG)
            } catch (_: EOFException) {
                it.close()
                null
            } catch (exc: IOException) {
                it.close()
                throw exc
            }
        }
    }

    /**
     * What the intake did with one resurrected payload.
     */
    private enum class PayloadIntake {

        /**
         * The intake took the payload, or it failed in a way that is reported and the payload deleted, such as failing to
         * resurrect, serialize or store. The pass goes on.
         */
        Handled,

        /**
         * The intake refused the payload without trying to store it, or cancelled the attempt. It does either only once the SDK
         * is shutting down: after a crash, whose teardown seals the intake or, with JVM crash capture off, stops its worker, or
         * when the SDK is disabled or closed, which stops its workers. The pass is interrupted.
         */
        Refused,
    }
}
