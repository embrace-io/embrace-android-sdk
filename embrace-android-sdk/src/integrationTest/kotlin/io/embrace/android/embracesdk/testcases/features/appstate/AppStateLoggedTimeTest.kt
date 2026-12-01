package io.embrace.android.embracesdk.testcases.features.appstate

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.opentelemetry.kotlin.attributes.AttributesMutator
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

    @Test
    fun `with recorded state on, an app's own value under the logged-at key stays off Embrace's copy and reaches its exporter`() {
        assertAppValueLeftOut(recordedStateConfig())
    }

    @Test
    fun `with recorded state off, an app's own value under the logged-at key stays off Embrace's copy and reaches its exporter`() {
        assertAppValueLeftOut(RemoteConfig())
    }

    private fun assertAppValueLeftOut(remoteConfig: RemoteConfig) {
        var tookAt = 0L
        testRule.runTest(
            persistedRemoteConfig = remoteConfig,
            testCaseAction = {
                val logger = appLogger()
                val pastTime = clock.now().millisToNanos()
                clock.tick(5_000)
                recordSession {
                    tookAt = clock.now().millisToNanos()
                    logger.emit(body = "app value, no time") { setStringAttribute(AppStateKeys.OBSERVED_TIME, APP_VALUE) }
                    logger.emit(body = "app value, given a time", timestamp = pastTime) {
                        setStringAttribute(AppStateKeys.OBSERVED_TIME, APP_VALUE)
                    }
                    embrace.logMessage("app value through the SDK", Severity.INFO, mapOf(AppStateKeys.OBSERVED_TIME to APP_VALUE))
                }
            },
            assertAction = {
                val logs = getDeliveredLogs(3) { it.body?.startsWith("app value") == true }.associateBy { checkNotNull(it.body) }
                fun loggedAt(body: String) = checkNotNull(logs[body]).attributes.orEmpty().filter { it.key == AppStateKeys.OBSERVED_TIME }
                assertEquals(emptyList<String?>(), loggedAt("app value, no time").map { it.data })
                assertEquals(emptyList<String?>(), loggedAt("app value through the SDK").map { it.data })
                assertEquals(listOf(tookAt.toString()), loggedAt("app value, given a time").map { it.data })
            },
            otelExportAssertion = {
                val exported = awaitLogs(3) { it.bodyValue?.asString()?.startsWith("app value") == true }
                exported.forEach { assertEquals(APP_VALUE, it.str(AppStateKeys.OBSERVED_TIME)) }
            },
        )
    }

    private fun assertLoggedTimes(remoteConfig: RemoteConfig) {
        var tookAt = 0L
        var pastTime = 0L
        testRule.runTest(
            persistedRemoteConfig = remoteConfig,
            testCaseAction = {
                val logger = appLogger()
                val destination = findDataSource<TestStateDataSource>().instrumentationArgs().destination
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
                    // an internal log call with a zero timestamp still gets the attribute
                    destination.addLog(SchemaType.Log(TelemetryAttributes()), LogSeverity.INFO, "SDK log given zero", false, 0L)
                }
            },
            assertAction = {
                val logs = getDeliveredLogs(6) { true }.associateBy { checkNotNull(it.body) }
                listOf("own observed time", "one time for both", "given now", "SDK log given zero").forEach { body ->
                    assertEquals(body, tookAt.toString(), checkNotNull(logs[body]).attr(AppStateKeys.OBSERVED_TIME))
                }
                assertNull(checkNotNull(logs["no time given"]).attr(AppStateKeys.OBSERVED_TIME))
                assertNull(checkNotNull(logs["the SDK's own log with no time given"]).attr(AppStateKeys.OBSERVED_TIME))
            },
            otelExportAssertion = {
                // the exporter still sees the app-chosen observed timestamp, and the SDK log's observed timestamp is when it was emitted
                val exported = awaitLogs(6) { !it.isAnyStateEvent() }.associateBy { it.bodyValue?.asString() }
                assertEquals(pastTime + 1, checkNotNull(exported["own observed time"]).observedTimestampEpochNanos)
                assertEquals(tookAt, checkNotNull(exported["the SDK's own log with no time given"]).observedTimestampEpochNanos)
            },
        )
    }

    private fun EmbraceActionInterface.appLogger(): Logger =
        embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger", version = "1.0.0")

    private fun Logger.emit(
        body: String,
        timestamp: Long? = null,
        observedTimestamp: Long? = null,
        attributes: AttributesMutator.() -> Unit = {},
    ) = emit(
        body = body,
        eventName = null,
        timestamp = timestamp,
        observedTimestamp = observedTimestamp,
        context = null,
        severityNumber = SeverityNumber.INFO,
        severityText = "INFO",
        attributes = attributes,
    )

    internal companion object {
        private const val APP_VALUE = "12345"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
