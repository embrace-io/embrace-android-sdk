package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * When a log was logged, apart from the time of its event, for a log whose caller gave it a time. This holds whether state capture
 * v2 is on or off.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateObservedTimeTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = listOf(Worker.Background.NonIoRegWorker)).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
        }
    }

    private val appLogs = RecordingAppLogExporter()

    @Test
    fun `with v2 off a timed app record gets the SDK's observed time, and an app's own value for it is dropped from Embrace's copy`() {
        assertObservedTimes(v2OffRemoteConfig())
    }

    @Test
    fun `with v2 on a timed app record gets the SDK's observed time, and an app's own value for it is dropped from Embrace's copy`() {
        assertObservedTimes(v2OnRemoteConfig())
    }

    private fun assertObservedTimes(remoteConfig: RemoteConfig) {
        var eventNanos = 0L
        var seenNanos = 0L
        testRule.runTest(
            persistedRemoteConfig = remoteConfig,
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    val logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")
                    clock.tick(10_000)
                    eventNanos = (clock.now() - 5_000).millisToNanos()
                    seenNanos = clock.now().millisToNanos()
                    logger.emit(body = "timed", timestamp = eventNanos)
                    logger.emit(body = "timed-with-own-value", timestamp = eventNanos) {
                        setStringAttribute(StateAttributeKeys.OBSERVED_TIME, APP_VALUE)
                    }
                    logger.emit(body = "untimed-with-own-value") {
                        setStringAttribute(StateAttributeKeys.OBSERVED_TIME, APP_VALUE)
                    }
                    logger.emit(body = "time-zero", timestamp = 0)
                    // an app logger that borrows the SDK's own scope name is still the app's
                    embrace.getOpenTelemetryKotlin().loggerProvider
                        .getLogger(name = testRule.services.otelSdkConfig.sdkName)
                        .emit(body = "timed-under-sdk-scope", timestamp = eventNanos)
                    embrace.logInfo("sdk-untimed")
                }
            },
            assertAction = {
                val stored = getSingleLogEnvelope().data.logs.orEmpty().associateBy { it.body }

                val timed = stored.getValue("timed")
                assertEquals(eventNanos, timed.timeUnixNano)
                assertEquals(seenNanos.toString(), timed.observedTime())
                assertEquals(seenNanos.toString(), stored.getValue("timed-with-own-value").observedTime())
                assertNull(stored.getValue("untimed-with-own-value").observedTime())
                assertNull(stored.getValue("time-zero").observedTime())
                assertNull(stored.getValue("sdk-untimed").observedTime())
                assertEquals(seenNanos.toString(), stored.getValue("timed-under-sdk-scope").observedTime())

                val exported = appLogs.await(1) { it.body == "timed" }.single()
                assertEquals(eventNanos, exported.timestamp)
                assertEquals(seenNanos, exported.observedTimestamp)
            },
        )
    }

    private fun Log.observedTime(): String? = attributes.payloadAttribute(StateAttributeKeys.OBSERVED_TIME)

    private companion object {
        const val APP_VALUE = "1234"
    }
}
