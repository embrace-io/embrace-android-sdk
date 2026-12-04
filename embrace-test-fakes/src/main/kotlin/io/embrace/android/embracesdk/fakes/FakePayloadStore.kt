package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.delivery.caching.SINGLE_FILE_PERSISTENCE_DEPRECATION
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.orchestrator.PayloadStore

class FakePayloadStore : PayloadStore {

    val storedSessionPartPayloads = mutableListOf<Envelope<SessionPartPayload>>()
    val storedLogPayloads = mutableListOf<Envelope<LogPayload>>()
    val storedAttachments = mutableListOf<Envelope<Pair<String, ByteArray>>>()
    val cachedSessionPartPayloads = mutableListOf<Envelope<SessionPartPayload>>()
    val cachedEmptyCrashPayloads = mutableListOf<Envelope<LogPayload>>()
    var crashCount: Int = 0

    @Deprecated(SINGLE_FILE_PERSISTENCE_DEPRECATION)
    override fun storeSessionPartPayload(envelope: Envelope<SessionPartPayload>) {
        storedSessionPartPayloads.add(envelope)
    }

    @Deprecated(SINGLE_FILE_PERSISTENCE_DEPRECATION)
    override fun cacheSessionPartSnapshot(envelope: Envelope<SessionPartPayload>) {
        cachedSessionPartPayloads.add(envelope)
    }

    override fun storeLogPayload(envelope: Envelope<LogPayload>) {
        storedLogPayloads.add(envelope)
    }

    override fun storeAttachment(envelope: Envelope<Pair<String, ByteArray>>) {
        storedAttachments.add(envelope)
    }

    override fun cacheEmptyCrashEnvelope(envelope: Envelope<LogPayload>) {
        cachedEmptyCrashPayloads.add(envelope)
    }

    override fun handleCrash(crashId: String) {
        crashCount++
    }
}
