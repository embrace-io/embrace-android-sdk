package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.internal.arch.schema.EmbType.System.Crash
import io.embrace.android.embracesdk.internal.arch.schema.EmbType.System.NativeCrash
import io.embrace.android.embracesdk.internal.arch.schema.EmbType.System.NetworkCapturedRequest
import io.embrace.android.embracesdk.internal.arch.schema.EmbType.System.ReactNativeCrash
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.PayloadType.Companion.fromValue
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.delivery.caching.SINGLE_FILE_PERSISTENCE_DEPRECATION
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeService
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.utils.UuidSource

internal class PayloadStoreImpl(
    private val intakeService: IntakeService,
    private val clock: Clock,
    private val processIdProvider: () -> String,
    private val uuidSource: UuidSource,
    private val sessionIdsProvider: () -> SessionIdsSnapshot,
) : PayloadStore {

    @Deprecated(SINGLE_FILE_PERSISTENCE_DEPRECATION)
    override fun storeSessionPartPayload(envelope: Envelope<SessionPartPayload>) {
        intakeService.take(
            intake = envelope,
            metadata = createMetadata(
                type = SupportedEnvelopeType.Session,
                payloadType = PayloadType.Session,
            ),
        )
    }

    @Deprecated(SINGLE_FILE_PERSISTENCE_DEPRECATION)
    override fun cacheSessionPartSnapshot(envelope: Envelope<SessionPartPayload>) {
        intakeService.take(
            intake = envelope,
            metadata = createMetadata(
                type = SupportedEnvelopeType.Session,
                complete = false,
                payloadType = PayloadType.Session,
            ),
        )
    }

    override fun storeLogPayload(envelope: Envelope<LogPayload>) {
        val type = findSupportedEnvelopeType(envelope.data.logs)
        val payloadType = getPayloadType(envelope)
        val payloadTypesHeader = getPayloadTypesHeader(envelope)
        intakeService.take(
            intake = envelope,
            metadata = createMetadata(
                type = type,
                payloadType = payloadType,
                payloadTypesHeader = payloadTypesHeader,
            ),
        )
    }

    override fun storeAttachment(envelope: Envelope<Pair<String, ByteArray>>) {
        intakeService.take(
            intake = envelope,
            metadata = createMetadata(
                type = SupportedEnvelopeType.Attachment,
                payloadType = PayloadType.Attachment,
            ),
        )
    }

    override fun cacheEmptyCrashEnvelope(envelope: Envelope<LogPayload>) {
        intakeService.take(
            intake = envelope,
            metadata = createMetadata(
                type = SupportedEnvelopeType.Crash,
                complete = false,
                payloadType = PayloadType.Unknown,
            ),
        )
    }

    override fun handleCrash(crashId: String) {
        intakeService.shutdown()
    }

    private fun findSupportedEnvelopeType(logs: List<Log>?): SupportedEnvelopeType {
        // look at emb.type in the first log. This assumes logs are homogenous.
        val embType: String? = logs?.firstOrNull()?.attributes?.findAttributeValue("emb.type")

        return when (embType) {
            Crash.value -> SupportedEnvelopeType.Crash
            NativeCrash.value -> SupportedEnvelopeType.Crash
            ReactNativeCrash.value -> SupportedEnvelopeType.Crash
            NetworkCapturedRequest.value -> SupportedEnvelopeType.Blob
            else -> SupportedEnvelopeType.Log
        }
    }

    /**
     * Constructs a [StoredTelemetryMetadata] object from the given [Envelope].
     */
    private fun createMetadata(
        type: SupportedEnvelopeType,
        complete: Boolean = true,
        payloadType: PayloadType,
        payloadTypesHeader: String = payloadType.value,
    ): StoredTelemetryMetadata {
        val sessionIds = sessionIdsProvider()
        return StoredTelemetryMetadata(
            timestamp = clock.now(),
            uuid = uuidSource.createUuid(),
            processIdentifier = processIdProvider(),
            envelopeType = type,
            complete = complete,
            payloadType = payloadType,
            payloadTypesHeader = payloadTypesHeader,
            userSessionId = sessionIds.userSessionId,
            sessionPartId = sessionIds.sessionPartId,
        )
    }

    /**
     * Returns the payload type for the given [Envelope].
     */
    private fun getPayloadType(envelope: Envelope<LogPayload>) = fromValue(
        envelope.data.logs?.firstOrNull()?.attributes?.findAttributeValue("emb.type"),
    )

    /**
     * Returns all unique payload types in the envelope as a comma-separated string.
     * Used for X-EM-PAYLOAD-TYPES header.
     */
    private fun getPayloadTypesHeader(envelope: Envelope<LogPayload>): String {
        return envelope.data.logs
            ?.mapNotNull { log -> log.attributes?.findAttributeValue("emb.type") }
            ?.distinct()
            ?.joinToString(",") ?: ""
    }
}
