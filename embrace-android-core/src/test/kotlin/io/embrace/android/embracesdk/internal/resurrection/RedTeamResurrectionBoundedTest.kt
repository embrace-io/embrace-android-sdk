package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.fakes.FakeCachedLogEnvelopeStore
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeIntakeService
import io.embrace.android.embracesdk.fakes.FakePayloadStorageService
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fixtures.fakeSessionStoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

internal class RedTeamResurrectionBoundedTest {

    // C14 Case 13: cached payload cut off mid-gzip body by process death is tracked and deleted
    @Test
    fun `cached payload truncated mid-gzip body is tracked and deleted without aborting resurrection`() {
        val fullGzip = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { gz ->
                gz.write("""{"data":{"spans":[{"name":"emb-session"}]}}""".repeat(10).toByteArray())
            }
        }.toByteArray()
        // Keep valid gzip header (first 10 bytes) + partial body, truncating trailer and end of deflate stream
        val truncatedGzip = fullGzip.copyOf(20)

        val cacheStorage = FakePayloadStorageService()
        val payloadStorage = FakePayloadStorageService()
        val intake = FakeIntakeService()
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)

        cacheStorage.store(fakeSessionStoredTelemetryMetadata) { stream ->
            stream.write(truncatedGzip)
        }

        val service = PayloadResurrectionServiceImpl(
            intakeService = intake,
            payloadStorageService = payloadStorage,
            cacheStorageService = cacheStorage,
            cachedLogEnvelopeStore = FakeCachedLogEnvelopeStore(),
            errorHandler = errorHandler,
            serializer = TestPlatformSerializer(),
        )

        val outcome = service.resurrectOldPayloads(nativeCrashServiceProvider = { null })
        assertEquals(ResurrectionOutcome.Complete, outcome)
        assertTrue(cacheStorage.storedPayloadMetadata().isEmpty())
        assertTrue(intake.intakeList.isEmpty())
        assertEquals(
            listOf(SdkErrorType.PayloadResurrectionPayloadFail.toString()),
            errorHandler.sdkErrorMessages.map { it.msg },
        )
    }
}
