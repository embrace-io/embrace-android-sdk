package io.embrace.android.embracesdk.testcases.features.appstate

import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * Which logs carry the logged-at attribute in Embrace's copy (only those handed an explicit timestamp) and which clock
 * reading it holds, with recorded state on and off.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateLoggedTimeTest(private val otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) { appStateSetup() }

    @Test
    fun `with recorded state on, explicitly timestamped app logs carry the SDK clock reading regardless of the app's observed timestamp`() {
        assertLoggedTimes(recordedStateConfig())
    }

    @Test
    fun `with recorded state off, explicitly timestamped app logs carry the SDK clock reading regardless of the app's observed timestamp`() {
        assertLoggedTimes(RemoteConfig())
    }

    private fun assertLoggedTimes(remoteConfig: RemoteConfig) {
        var tookAt = 0L
        var pastTime = 0L
        testRule.runTest(
            persistedRemoteConfig = remoteConfig,
            testCaseAction = {
                val logger = appLogger()
                pastTime = clock.now().millisToNanos()
                clock.tick(5_000)
                recordSession {
                    tookAt = clock.now().millisToNanos()
                    // a past time and an observed time of the app's own
                    logger.emit(body = "own observed time", timestamp = pastTime, observedTimestamp = pastTime + 1)
                    // one past time given for both of the record's times
                    logger.emit(body = "one time for both", timestamp = pastTime, observedTimestamp = pastTime)
                    // the present moment given as the time
                    logger.emit(body = "given now", timestamp = tookAt)
                    // no time given at all
                    logger.emit(body = "no time given")
                    embrace.logInfo("the SDK's own log with no time given")
                }
            },
            assertAction = {
                val logs = getDeliveredLogs(5) { true }.associateBy { checkNotNull(it.body) }
                listOf("own observed time", "one time for both", "given now").forEach { body ->
                    assertEquals(body, tookAt.toString(), checkNotNull(logs[body]).attr(AppStateKeys.OBSERVED_TIME))
                }
                assertNull(checkNotNull(logs["no time given"]).attr(AppStateKeys.OBSERVED_TIME))
                assertNull(checkNotNull(logs["the SDK's own log with no time given"]).attr(AppStateKeys.OBSERVED_TIME))
            },
            otelExportAssertion = {
                // the exporter still sees the app-chosen observed timestamp, and the SDK log's observed timestamp is when it was emitted
                val exported = awaitLogs(5) { !it.isAnyStateEvent() }.associateBy { it.bodyValue?.asString() }
                assertEquals(pastTime + 1, checkNotNull(exported["own observed time"]).observedTimestampEpochNanos)
                assertEquals(tookAt, checkNotNull(exported["the SDK's own log with no time given"]).observedTimestampEpochNanos)
            },
        )
    }

    private fun EmbraceActionInterface.appLogger(): Logger =
        embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger", version = "1.0.0")

    private fun Logger.emit(body: String, timestamp: Long? = null, observedTimestamp: Long? = null) = emit(
        body = body,
        eventName = null,
        timestamp = timestamp,
        observedTimestamp = observedTimestamp,
        context = null,
        severityNumber = SeverityNumber.INFO,
        severityText = "INFO",
    )

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
