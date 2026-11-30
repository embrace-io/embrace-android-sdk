package io.embrace.android.embracesdk.internal.delivery

import io.embrace.android.embracesdk.internal.comms.api.Endpoint
import io.embrace.android.embracesdk.internal.payload.Envelope
import kotlinx.serialization.KSerializer

/**
 * Enumerates the different types of telemetry that are supported when persisting to disk.
 */
@Suppress("UNCHECKED_CAST")
enum class SupportedEnvelopeType(
    val envelopeSerializer: KSerializer<Envelope<*>>?,
    val priority: String,
    val endpoint: Endpoint,
) {

    Crash(Envelope.logEnvelopeSerializer as KSerializer<Envelope<*>>, "p1", Endpoint.Logs),
    Session(Envelope.sessionEnvelopeSerializer as KSerializer<Envelope<*>>, "p3", Endpoint.Sessions),
    Attachment(null, "p4", Endpoint.Attachments),
    Log(Envelope.logEnvelopeSerializer as KSerializer<Envelope<*>>, "p5", Endpoint.Logs),
    Blob(Envelope.logEnvelopeSerializer as KSerializer<Envelope<*>>, "p7", Endpoint.Logs),
    ;

    companion object {
        private val valueMap =
            SupportedEnvelopeType.entries.associateBy(SupportedEnvelopeType::priority)

        /**
         * Returns the [SupportedEnvelopeType] that corresponds to the given priority, if any.
         */
        fun fromPriority(priority: String): SupportedEnvelopeType? = valueMap[priority]
    }
}
