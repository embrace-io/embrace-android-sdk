package io.embrace.android.embracesdk.internal.storage.migration

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Belongs at:
 * embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/storage/migration/MigrationBudgetRedTeamTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-core:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.storage.migration.MigrationBudgetRedTeamTest"
 */
internal class MigrationBudgetRedTeamTest {

    /**
     * Finding 10 (C1 / F1-11): ConfigLoadServices wires MigrationBudget with migrationWorker (emb-migration),
     * even though prefsMigration runs on a separate prefsMigrationWorker (emb-prefs-migration). When prefsMigration
     * times out while emb-migration happens to be running another job, MigrationBudget attributes the timeout to
     * emb-migration's runningErrorType (StorageMigrationFail) instead of PrefsMigrationFail.
     */
    @Test
    fun `timeout awaiting a job on prefsMigrationWorker is attributed to PrefsMigrationFail even if migrationWorker is busy`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val telemetryWorker = MigrationWorker(errorHandler)
        val prefsWorker = MigrationWorker(errorHandler)
        val budget = MigrationBudget(telemetryWorker, errorHandler, budgetMs = 50L)

        val release = CountDownLatch(1)
        val telemetryRunning = CountDownLatch(1)
        try {
            telemetryWorker.submit("telemetry-move", Unit, SdkErrorType.StorageMigrationFail) {
                telemetryRunning.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            assertTrue(telemetryRunning.await(5, TimeUnit.SECONDS))

            val prefsHandle = prefsWorker.submit("prefs", false, SdkErrorType.PrefsMigrationFail) {
                release.await(5, TimeUnit.SECONDS)
                true
            }

            budget.await(prefsHandle, SdkErrorType.PrefsMigrationFail)

            assertEquals(
                listOf(SdkErrorType.PrefsMigrationFail.toString()),
                errorHandler.sdkErrorMessages.map { it.msg },
            )
        } finally {
            release.countDown()
        }
    }
}
