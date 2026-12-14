package io.embrace.android.embracesdk.testcases.persistence

import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.fixtures.FAKE_SESSION_PART_ID
import io.embrace.android.embracesdk.fixtures.FAKE_USER_SESSION_ID
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * Belongs at:
 * embrace-android-sdk/src/integrationTest/kotlin/io/embrace/android/embracesdk/testcases/persistence/LegacyTelemetryAwaitRedTeamTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-sdk:testDebugIntegrationTest --tests "io.embrace.android.embracesdk.testcases.persistence.LegacyTelemetryAwaitRedTeamTest"
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class LegacyTelemetryAwaitRedTeamTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) {
        EmbraceSetupInterface(
            workersToFake = listOf(Worker.Background.PersistenceWorker),
            fakeStorageLayer = true,
        ).apply {
            getFakedWorkerExecutor(Worker.Background.PersistenceWorker).blockingMode = false
        }
    }

    /**
     * Finding 1 (C1 / F1-19): When an initial session part is started during enable() (e.g. foreground start or
     * background activity enabled), SessionPartWriterImpl calls directoryStore.create() BEFORE triggerPayloadSend()
     * awaits the legacy telemetry migration. StoredEntryIndex lazily caches the pre-migration directory listing and
     * never observes session parts moved into xcor/telemetry/pending/session_parts by the migration.
     */
    @Test
    fun `migrated session part moved during await is still resurrected when an initial session part started`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                pctMultiFilePersistenceEnabled = 100.0f,
                backgroundActivityConfig = BackgroundActivityRemoteConfig(threshold = 100.0f),
            ),
            setupAction = {
                val seed = lazy {
                    persistSessionPart(
                        userSessionId = FAKE_USER_SESSION_ID,
                        sessionPartId = FAKE_SESSION_PART_ID,
                    )
                }
                awaitLegacyTelemetryMigration = { seed.value }
            },
            testCaseAction = {},
            assertAction = {
                val envelope = getSessionEnvelopes(1, assertOrdering = false).single()
                assertEquals(FAKE_SESSION_PART_ID, envelope.getSessionPartId())
            },
        )
    }
}
