package io.embrace.android.embracesdk.testcases

import android.app.Activity
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.session.UserSessionEvent
import io.embrace.android.embracesdk.session.UserSessionEventListener
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.kotlin.semconv.UserAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Target path:
 * embrace-android-sdk/src/integrationTest/kotlin/io/embrace/android/embracesdk/testcases/RedTeamLifecycleAndSessionTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-sdk:testDebugIntegrationTest --tests "io.embrace.android.embracesdk.testcases.RedTeamLifecycleAndSessionTest"
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class RedTeamLifecycleAndSessionTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode) {
        val workers = listOf(
            Worker.Background.NonIoRegWorker,
            Worker.Background.PersistenceWorker,
            Worker.Background.PeriodicCacheWorker,
        )
        EmbraceSetupInterface(workersToFake = workers).apply {
            workers.forEach { getFakedWorkerExecutor(it).blockingMode = false }
        }
    }

    @Test
    fun `initial session span carries user identifier set before start`() {
        testRule.runTest(
            setupAction = {
                foregroundProcessAtStart = true
            },
            preSdkStartAction = {
                embrace.userIdentifier = "pre-start-user"
            },
            testCaseAction = {
                val activity = Robolectric.buildActivity(Activity::class.java)
                activity.create().start().resume()
                testRule.setup.shadowMainLooper.idle()
                clock.tick(SESSION_DURATION_MS)
                activity.pause().stop()
                testRule.setup.shadowMainLooper.idle()
                testRule.setup.runBackgroundDebounce()
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                assertEquals("pre-start-user", envelope.metadata?.userId)
                assertEquals(
                    "pre-start-user",
                    envelope.findSessionPartSpan().attributes?.findAttributeValue(UserAttributes.USER_ID),
                )
            },
        )
    }

    @Test
    fun `clearing persisted user identifier before start omits user id from initial session span`() {
        testRule.runTest(
            setupAction = {
                foregroundProcessAtStart = true
                seedPersistedSdkState {
                    userId = "persisted-user"
                }
            },
            preSdkStartAction = {
                embrace.userIdentifier = null
            },
            testCaseAction = {
                val activity = Robolectric.buildActivity(Activity::class.java)
                activity.create().start().resume()
                testRule.setup.shadowMainLooper.idle()
                clock.tick(SESSION_DURATION_MS)
                activity.pause().stop()
                testRule.setup.shadowMainLooper.idle()
                testRule.setup.runBackgroundDebounce()
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                assertNull(envelope.metadata?.userId)
                assertNull(
                    envelope.findSessionPartSpan().attributes?.findAttributeValue(UserAttributes.USER_ID),
                )
            },
        )
    }

    @Test
    fun `removing an unregistered user session event listener before start does not cancel a listener added at start`() {
        val events = CopyOnWriteArrayList<UserSessionEvent>()
        val listener = UserSessionEventListener { events.add(it) }

        testRule.runTest(
            preSdkStartAction = {
                embrace.removeUserSessionEventListener(listener)
            },
            sdkConfig = {
                userSession {
                    addListener(listener)
                }
            },
            testCaseAction = {
                recordSession {
                    awaitUserSessionEvents()
                }
            },
            assertAction = {
                assertTrue(
                    "Listener added in Embrace.start() should receive UserSessionActive",
                    events.any { it is UserSessionEvent.UserSessionActive },
                )
            },
        )
    }

    @Test
    fun `background process start past the startup window with background capture off does not mark the first foreground session as background-only`() {
        var foregroundStartMs = 0L

        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = false,
                ),
            ),
            testCaseAction = {
                // Process starts in background; advance past BACKGROUND_STARTUP_WINDOW_MS (5,000 ms).
                clock.tick(PAST_BACKGROUND_WINDOW_MS)
                testRule.setup.getFakedWorkerExecutor(Worker.Background.NonIoRegWorker)
                    .moveForwardAndRunBlocked(PAST_BACKGROUND_WINDOW_MS)

                foregroundStartMs = clock.now()
                val activity = Robolectric.buildActivity(Activity::class.java)
                activity.create().start().resume()
                testRule.setup.shadowMainLooper.idle()
                clock.tick(SESSION_DURATION_MS)
                activity.pause().stop()
                testRule.setup.shadowMainLooper.idle()
                testRule.setup.runBackgroundDebounce()
            },
            assertAction = {
                val sessionSpan = getSingleSessionEnvelope().findSessionPartSpan()
                assertEquals(
                    "foreground",
                    sessionSpan.attributes?.findAttributeValue(EmbSessionAttributes.EMB_STATE),
                )
                assertNull(
                    "Foreground session part must not carry emb.is_background_only_part",
                    sessionSpan.attributes?.findAttributeValue(EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART),
                )
                assertEquals(foregroundStartMs, sessionSpan.startTimeNanos?.nanosToMillis())
            },
        )
    }

    internal companion object {
        private const val SESSION_DURATION_MS = 30_000L
        private const val PAST_BACKGROUND_WINDOW_MS = 6_000L

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
