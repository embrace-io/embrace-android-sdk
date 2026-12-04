package io.embrace.android.embracesdk.testframework

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakePayloadStorageService
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.storage.SdkDir
import java.util.zip.GZIPInputStream

internal fun FakePayloadStorageService.persistedSessionParts(): List<Envelope<SessionPartPayload>> {
    val serializer = TestPlatformSerializer()
    val stored = storedPayloadMetadata()
        .filter { it.payloadType == PayloadType.Session && it.complete }
        .map { metadata ->
            serializer.fromJson(GZIPInputStream(loadPayloadAsStream(metadata)), Envelope.sessionEnvelopeSerializer)
        }

    val sessionsDir = testSdkStorage(ApplicationProvider.getApplicationContext<Context>())
        .dir(SdkDir.TelemetryPendingSessionParts)
        .toFile()
    val reconstructionService = SessionReconstructionService(lazyOf(sessionsDir), FakeErrorHandler())
    val onDisk = (sessionsDir.list() ?: emptyArray())
        .mapNotNull(SessionPartDirectory::fromDirName)
        .sortedWith(SessionPartDirectory.comparator)
        .mapNotNull { reconstructionService.reconstruct(it)?.envelope }

    return stored + onDisk
}
