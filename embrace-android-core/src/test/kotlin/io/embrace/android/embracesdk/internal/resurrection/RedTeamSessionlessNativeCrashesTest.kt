package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.concurrency.BlockableExecutorService
import io.embrace.android.embracesdk.fakes.FakeCachedLogEnvelopeStore
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeNativeCrashService
import io.embrace.android.embracesdk.fakes.FakePayloadStorageService
import io.embrace.android.embracesdk.fakes.FakeSchedulingService
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeServiceImpl
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Two launches in a row die of a native crash with no session part active (for example in the background with
 * background activity off, or before the first part starts), and the second dies before it resurrects anything.
 * The next launch finds two crash files that carry the same placeholder session part id, "null".
 */
internal class RedTeamSessionlessNativeCrashesTest {

    private lateinit var nativeCrashService: FakeNativeCrashService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var resurrectionService: PayloadResurrectionServiceImpl

    @Before
    fun setUp() {
        val payloadStorageService = FakePayloadStorageService()
        val cacheStorageService = FakePayloadStorageService()
        val serializer = TestPlatformSerializer()
        nativeCrashService = FakeNativeCrashService()
        errorHandler = FakeErrorHandler(false)
        val intakeService = IntakeServiceImpl(
            FakeSchedulingService(),
            payloadStorageService,
            cacheStorageService,
            errorHandler,
            serializer,
            PriorityWorker(BlockableExecutorService(blockingMode = false)),
        )
        resurrectionService = PayloadResurrectionServiceImpl(
            intakeService = intakeService,
            payloadStorageService = payloadStorageService,
            cacheStorageService = cacheStorageService,
            cachedLogEnvelopeStore = FakeCachedLogEnvelopeStore(),
            errorHandler = errorHandler,
            serializer = serializer,
        )
    }

    @Test
    fun `two native crashes with no session part are both sent`() {
        val first = sessionlessCrash("native-crash-1", timestamp = 1_000L)
        val second = sessionlessCrash("native-crash-2", timestamp = 2_000L)
        nativeCrashService.addNativeCrashData(first)
        nativeCrashService.addNativeCrashData(second)

        resurrect()

        assertEquals(
            listOf(first.nativeCrashId, second.nativeCrashId),
            nativeCrashService.nativeCrashesSent.map { it.first.nativeCrashId },
        )
    }

    @Test
    fun `a native crash that is not sent is either kept for a later launch or reported`() {
        val first = sessionlessCrash("native-crash-1", timestamp = 1_000L)
        val second = sessionlessCrash("native-crash-2", timestamp = 2_000L)
        nativeCrashService.addNativeCrashData(first)
        nativeCrashService.addNativeCrashData(second)

        resurrect()

        val sent = nativeCrashService.nativeCrashesSent.map { it.first.nativeCrashId }.toSet()
        val kept = nativeCrashService.getNativeCrashes().map { it.nativeCrashId }.toSet()
        val unaccounted = setOf(first.nativeCrashId, second.nativeCrashId) - sent - kept
        assertTrue(
            "crashes deleted without being sent, and no SDK error tracked: $unaccounted",
            unaccounted.isEmpty() || errorHandler.sdkErrorMessages.isNotEmpty(),
        )
    }

    private fun resurrect() {
        val thread = Thread {
            resurrectionService.resurrectOldPayloads({ nativeCrashService }, { null }, { emptySet() })
        }
        thread.start()
        thread.join(5000)
    }

    private fun sessionlessCrash(id: String, timestamp: Long) = NativeCrashData(
        nativeCrashId = id,
        sessionPartId = "null",
        userSessionId = "null",
        timestamp = timestamp,
        crash = null,
        symbols = null,
    )
}
