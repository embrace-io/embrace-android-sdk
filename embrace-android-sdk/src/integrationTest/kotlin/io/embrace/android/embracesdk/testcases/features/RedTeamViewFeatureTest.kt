package io.embrace.android.embracesdk.testcases.features

import android.app.Activity
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbViewAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric

/**
 * Target path:
 * embrace-android-sdk/src/integrationTest/kotlin/io/embrace/android/embracesdk/testcases/features/RedTeamViewFeatureTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-sdk:testDebugIntegrationTest --tests "io.embrace.android.embracesdk.testcases.features.RedTeamViewFeatureTest"
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class RedTeamViewFeatureTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode) {
        val workers = listOf(Worker.Background.PersistenceWorker, Worker.Background.PeriodicCacheWorker)
        EmbraceSetupInterface(workersToFake = workers).apply {
            workers.forEach { getFakedWorkerExecutor(it).blockingMode = false }
        }
    }

    @Test
    fun `startView and endView before start return false and are not replayed after start`() {
        testRule.runTest(
            preSdkStartAction = {
                assertFalse(embrace.startView("PreStartView"))
                assertFalse(embrace.endView("PreStartView"))
            },
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                val viewNames = getSingleSessionEnvelope()
                    .findSpansOfType(EmbType.Ux.View)
                    .mapNotNull { it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) }
                assertFalse(viewNames.contains("PreStartView"))
            },
        )
    }

    @Test
    fun `manual view started in foreground can be ended in background with background capture off`() {
        var startTimeMs = 0L
        var endTimeMs = 0L

        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = false,
                ),
            ),
            testCaseAction = {
                recordSession(isBackgroundActivityEnabled = false) {
                    startTimeMs = clock.now()
                    assertTrue(embrace.startView("BgEndedView"))
                }
                clock.tick(2_000L)
                endTimeMs = clock.now()
                assertTrue(embrace.endView("BgEndedView"))
                clock.tick(2_000L)
                recordSession(isBackgroundActivityEnabled = false)
            },
            assertAction = {
                val (firstSession, secondSession) = getSessionEnvelopes(2)
                assertNull(
                    firstSession.findSpansOfType(EmbType.Ux.View)
                        .singleOrNull { it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) == "BgEndedView" },
                )
                val completedInSecond = secondSession.findSpansOfType(EmbType.Ux.View)
                    .single { it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) == "BgEndedView" }
                assertEquals(startTimeMs, completedInSecond.startTimeNanos?.nanosToMillis())
                assertEquals(endTimeMs, completedInSecond.endTimeNanos?.nanosToMillis())
            },
        )
    }

    @Test
    fun `disabling the SDK while manual and automatic views are open rejects further view calls cleanly`() {
        testRule.runTest(
            testCaseAction = {
                val activity = Robolectric.buildActivity(Activity::class.java)
                activity.create().start().resume()
                testRule.setup.shadowMainLooper.idle()
                assertTrue(embrace.startView("OpenAtDisable"))

                embrace.disable()

                assertFalse(embrace.startView("AfterDisable"))
                assertFalse(embrace.endView("OpenAtDisable"))
                activity.pause().stop()
                testRule.setup.shadowMainLooper.idle()
            },
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
