package io.embrace.android.embracesdk.internal.delivery.intake

import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.delivery.debug.DeliveryTracer
import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollup
import io.embrace.android.embracesdk.internal.delivery.scheduling.SchedulingService
import io.embrace.android.embracesdk.internal.delivery.storage.PayloadStorageService
import io.embrace.android.embracesdk.internal.delivery.storage.StorageOutcome
import io.embrace.android.embracesdk.internal.delivery.storage.storeAttachment
import io.embrace.android.embracesdk.internal.delivery.traceSection
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.utils.CountingOutputStream
import io.embrace.android.embracesdk.internal.utils.SystemTrace
import io.embrace.android.embracesdk.internal.utils.TraceCounter
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicReference

class IntakeServiceImpl(
    private val schedulingService: SchedulingService,
    private val payloadStorageService: PayloadStorageService,
    private val cacheStorageService: PayloadStorageService,
    private val errorHandler: ErrorHandler,
    private val serializer: PlatformSerializer,
    private val worker: PriorityWorker<StoredTelemetryMetadata>,
    private val spanRollup: SpanRollup,
    private val deliveryTracer: DeliveryTracer? = null,
    private val shutdownTimeoutMs: Long = 3000,
) : IntakeService {

    /**
     * The bytes handed to storage, counted before storage compresses them.
     */
    private val serializedBytes = TraceCounter("sf-bytes-serialized")

    // The pending and last cached payload of each envelope type, which a newer cached payload of that type supersedes.
    // This assumes cached payloads come only from the current process, so a session snapshot is always of the current
    // session part, and a snapshot of a newer part makes any older one redundant because that part's complete payload
    // has already been taken. Anything that caches snapshots of other parts, such as parts read back from disk, would
    // delete the snapshots it doesn't supersede, so it must take them in complete instead.
    private val cachingTasks: MutableMap<SupportedEnvelopeType, Future<*>> = ConcurrentHashMap()
    private val lastCachedEntry: MutableMap<SupportedEnvelopeType, StoredTelemetryMetadata> = ConcurrentHashMap()

    // State machine for crash teardown. Transitions are one-way: Active → CrashReceived → Sealed.
    // Once a crash-terminating payload is taken we stop the scheduler and worker, and persist every complete payload
    // synchronously so it lands before the process dies. The crash teardown ends with [shutdown], which seals the service.
    private val state = AtomicReference(State.Active)

    override fun shutdown() {
        // The crash teardown ends here, so reject any later intake rather than store it synchronously on the caller's
        // thread in a process that survives the crash.
        state.compareAndSet(State.CrashReceived, State.Sealed)
        worker.shutdownAndWait(shutdownTimeoutMs)
    }

    override fun take(
        intake: Envelope<*>,
        metadata: StoredTelemetryMetadata,
        staleEntry: StoredTelemetryMetadata?,
        onStored: (() -> Unit)?,
    ): Future<IntakeResult> {
        deliveryTracer?.onTake(metadata)

        if (metadata.isCrashTerminatingProcess() && metadata.complete) {
            if (state.compareAndSet(State.Active, State.CrashReceived)) {
                schedulingService.shutdown()
                // A snapshot still queued on the worker would run after the crash, possibly after the complete crashing part,
                // so cancel it. One that is already being written can't be stopped.
                cachingTasks.values.forEach { worker.cancelAndRemove(it) }
                // non-blocking shutdown: reject subsequent submissions but defer the drain to
                // payloadStore.handleCrash's later intakeService.shutdown() call
                worker.shutdownAndWait(0)
                return immediateFuture(processIntake(intake, metadata, staleEntry, onStored))
            }
            return immediateFuture(IntakeResult.NotAttempted)
        }

        // The worker is shut down once a crash is detected, so a complete payload arriving before the service is sealed must be
        // persisted synchronously (like resurrected session parts) or be unrecoverably lost. A snapshot is rejected: the
        // crashing part is either taken complete or written in place, and a snapshot of it that lands after it would be
        // resurrected as a duplicate on the next launch.
        if (state.get() == State.CrashReceived) {
            if (!metadata.complete) {
                return immediateFuture(IntakeResult.NotAttempted)
            }
            return immediateFuture(processIntake(intake, metadata, staleEntry, onStored))
        }

        if (state.get() != State.Active) {
            return immediateFuture(IntakeResult.NotAttempted)
        }

        val future = worker.submit(
            priorityInfo = metadata,
            callable = Callable {
                processIntake(
                    intake = intake,
                    metadata = metadata,
                    staleEntry = staleEntry,
                    onStored = onStored,
                )
            },
        )

        // cancel any cache attempts that are already pending to avoid unnecessary I/O, and evict
        // from the queue so superseded envelopes aren't retained until the worker drains the runnable
        if (!metadata.complete) {
            val prev = cachingTasks[metadata.envelopeType]
            cachingTasks[metadata.envelopeType] = future
            prev?.let { worker.cancelAndRemove(it) }
        }

        return future
    }

    /**
     * Stores the payload and returns the [IntakeResult]. An attempt that throws before storage reports an outcome is
     * [IntakeResult.NotAttempted], while one that throws after the payload is on disk is still [IntakeResult.Stored].
     */
    @Suppress("UNCHECKED_CAST")
    private fun processIntake(
        intake: Envelope<*>,
        metadata: StoredTelemetryMetadata,
        staleEntry: StoredTelemetryMetadata?,
        onStored: (() -> Unit)?,
    ): IntakeResult {
        var result = IntakeResult.NotAttempted
        guardIntake {
            val service = when {
                metadata.complete -> payloadStorageService
                else -> cacheStorageService
            }
            val outcome = SystemTrace.trace(metadata.traceSection("intake-process")) {
                service.store(metadata) { stream ->
                    val counted = CountingOutputStream(stream)
                    val envelopeSerializer = metadata.envelopeType.envelopeSerializer
                    if (envelopeSerializer != null) {
                        val envelope = rollupSpans(intake, metadata)
                        SystemTrace.trace(metadata.traceSection("payload-json-serialize")) {
                            serializer.toJson(envelope, envelopeSerializer, counted)
                        }
                    } else { // payload doesn't require serialization
                        val pair = intake.data as Pair<String, ByteArray>
                        storeAttachment(counted, pair.second, pair.first)
                    }
                    serializedBytes.add(counted.written)
                }
            }

            // Return non-successful outcomes early.
            // A payload storage rejected may succeed in a later attempt, but one that failed won't.
            result = when (outcome) {
                StorageOutcome.Rejected -> IntakeResult.RetryableFailure
                StorageOutcome.Failed -> IntakeResult.PermanentFailure
                StorageOutcome.Stored -> IntakeResult.Stored
            }
            if (result != IntakeResult.Stored) {
                return@guardIntake
            }

            // the payload is now on disk, so any other copy the caller holds is safe to discard
            guardIntake {
                onStored?.invoke()
            }

            val entryToCleanup = staleEntry ?: takeSupersededCacheEntry(metadata)

            if (metadata.complete) {
                deliveryTracer?.onPayloadIntake(metadata)
                if (state.get() == State.Active) {
                    schedulingService.onPayloadIntake()
                }
            } else if (!cacheableEnvelopeTypes.contains(metadata.envelopeType)) {
                errorHandler.trackSdkError(
                    SdkErrorType.IntakeUnexpectedType,
                    IllegalStateException("Unexpected envelope type cache attempt: ${metadata.envelopeType}"),
                )
            }

            entryToCleanup?.let {
                cacheStorageService.delete(it)
            }
        }
        return result
    }

    /**
     * Returns the cache entry [metadata] supersedes, if any, and stops tracking it:
     *
     * - An incomplete payload (i.e. a cached snapshot not ready for delivery) supersedes the last cached entry of its envelope
     *   type and replaces it
     * - A complete native crash supersedes nothing: it is always an earlier process's, so this process may still need its
     *   empty crash envelope
     * - Any other complete payload (i.e. ready for delivery) supersedes the last cached entry of its envelope type, which isn't
     *   replaced
     */
    private fun takeSupersededCacheEntry(metadata: StoredTelemetryMetadata): StoredTelemetryMetadata? = when {
        !metadata.complete -> lastCachedEntry.put(metadata.envelopeType, metadata)
        metadata.payloadType == PayloadType.NativeCrash -> null
        else -> lastCachedEntry.remove(metadata.envelopeType)
    }

    /**
     * Rolls up the spans of a session payload. Every session payload is stored through here, so none can skip the rollup.
     */
    private fun rollupSpans(intake: Envelope<*>, metadata: StoredTelemetryMetadata): Envelope<*> {
        val payload = intake.data
        if (metadata.envelopeType != SupportedEnvelopeType.Session || payload !is SessionPartPayload) {
            return intake
        }
        val rolledUp = spanRollup.rollup(payload, metadata.complete)
        return when {
            rolledUp === payload -> intake
            else -> Envelope(intake.resource, intake.metadata, intake.version, intake.type, rolledUp)
        }
    }

    private inline fun guardIntake(action: () -> Unit) {
        errorHandler.guardSdkCode(SdkErrorType.IntakeFail) {
            try {
                action()
            } catch (exc: IOException) {
                if (exc is InterruptedIOException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    private fun immediateFuture(value: IntakeResult): Future<IntakeResult> = FutureTask { value }.apply { run() }

    private fun StoredTelemetryMetadata.isCrashTerminatingProcess(): Boolean =
        payloadType == PayloadType.JvmCrash || payloadType == PayloadType.ReactNativeCrash

    private enum class State {
        Active,
        CrashReceived,
        Sealed,
    }

    private companion object {
        private val cacheableEnvelopeTypes = listOf(SupportedEnvelopeType.Session, SupportedEnvelopeType.Crash)
    }
}
