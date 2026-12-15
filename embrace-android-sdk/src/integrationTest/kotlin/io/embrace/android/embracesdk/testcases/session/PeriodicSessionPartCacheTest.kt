package io.embrace.android.embracesdk.testcases.session

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpanSnapshotOfType
import io.embrace.android.embracesdk.assertions.returnIfConditionMet
import io.embrace.android.embracesdk.fakes.FakePayloadStorageService
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.internal.session.getSessionProperty
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.assertions.assertMatches
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.zip.GZIPInputStream

/**
 * Asserts that the session is periodically cached.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class PeriodicPartCacheTest(
    private val otelSdkMode: OtelSdkMode,
) {

    private lateinit var cacheStorageService: FakePayloadStorageService

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) {
        EmbraceSetupInterface(
            fakeStorageLayer = true,
            workersToFake = listOf(Worker.Background.PeriodicCacheWorker),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.PeriodicCacheWorker).blockingMode = false
        }.also {
            cacheStorageService = checkNotNull(it.fakeCacheStorageService)
        }
    }

    @Test
    fun `session is periodically cached`() {
        var snapshot: Envelope<SessionPartPayload>? = null
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 0f),
            testCaseAction = {
                recordSession {
                    embrace.addUserSessionProperty("Test", "Test", PropertyScope.Permanent)
                    testRule.setup.getFakedWorkerExecutor(Worker.Background.PeriodicCacheWorker)
                        .moveForwardAndRunBlocked(PERIODIC_CACHE_INTERVAL_MS)
                    snapshot = returnIfConditionMet(
                        waitTimeMs = 1000,
                        desiredValueSupplier = { cacheStorageService.getLastCachedPart() },
                        dataProvider = { cacheStorageService.getLastCachedPart() },
                        condition = { data ->
                            data != null && data.findSpanSnapshotOfType(EmbType.Ux.Session).getSessionProperty("Test") != null
                        },
                        errorMessageSupplier = { "Timeout waiting for cached session" }
                    )
                    // resurrection must not take this process's own snapshot for a previous process's
                    assertEquals(emptyList<StoredTelemetryMetadata>(), cacheStorageService.getUndeliveredPayloads())
                    embrace.addUserSessionProperty("Test", "Passed", PropertyScope.Permanent)
                }
            },
            assertAction = {
                val endMessage = checkNotNull(snapshot)
                val span = endMessage.findSpanSnapshotOfType(EmbType.Ux.Session)
                assertEquals("Test", span.getSessionProperty("Test"))
                span.attributes?.assertMatches(
                    mapOf(
                        EmbSessionAttributes.EMB_CLEAN_EXIT to false,
                        EmbSessionAttributes.EMB_TERMINATED to true
                    )
                )
                val completedMessage = getSingleSessionEnvelope()
                val completedSpan = completedMessage.findSessionPartSpan()
                assertEquals("Passed", completedSpan.getSessionProperty("Test"))
                completedSpan.attributes?.assertMatches(
                    mapOf(
                        EmbSessionAttributes.EMB_CLEAN_EXIT to true,
                        EmbSessionAttributes.EMB_TERMINATED to false
                    )
                )
            }
        )
    }

    private fun FakePayloadStorageService.getLastCachedPart(): Envelope<SessionPartPayload>? =
        storedPayloadMetadata()
            .filter { it.payloadType == PayloadType.Session }
            .let { sessions ->
                return if (sessions.isEmpty()) {
                    null
                } else {
                    // payload can be deleted by a newer snapshot between listing and loading
                    val stream = loadPayloadAsStream(sessions.last()) ?: return null
                    return TestPlatformSerializer().fromJson(
                        GZIPInputStream(stream),
                        Envelope.sessionEnvelopeSerializer
                    )
                }
            }

    internal companion object {
        private const val PERIODIC_CACHE_INTERVAL_MS = 2000L

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
