package io.embrace.android.embracesdk.testcases.features.appstate

import android.app.Activity
import android.os.Build
import android.view.FrameMetrics
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.opentelemetry.api.common.AttributeKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.FrameMetricsBuilder

@OptIn(ExperimentalSemconv::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateScreenTest(private val otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) {
        appStateSetup(simulatedSdkInt = Build.VERSION_CODES.R)
    }

    private val screenConfig = recordedStateConfig(
        RemoteConfig(pctNavigationStateCaptureEnabled = 100f, pctSmoothnessEnabled = 100f),
    )

    @Test
    fun `before any screen is shown the screen value is marked as generated and the network value is not`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = screenConfig,
            testCaseAction = {
                embrace.logInfo("before any screen")
                recordSession {}
            },
            assertAction = {
                val log = getDeliveredLogs(1) { it.body == "before any screen" }.single()
                val packed = checkNotNull(log.attr(AppStateKeys.PACKED))
                assertEquals(true, packed.split(";").contains("screen-automatic~Initializing"))
                val stamped = unpack(packed)
                assertEquals("Initializing" to true, stamped["screen-automatic"])
                assertEquals(false, stamped.getValue("network").second)
            },
            otelExportAssertion = {
                val log = awaitLogs(1) { it.bodyValue?.asString() == "before any screen" }.single()
                assertEquals("Initializing", log.str(AppStateKeys.VALUE + "screen-automatic"))
                assertEquals(AppStateKeys.SYSTEM, log.str(AppStateKeys.VALUE_TYPE + "screen-automatic"))
                assertNull(log.str(AppStateKeys.VALUE_TYPE + "network"))
            },
        )
    }

    @Test
    fun `going to the background changes the screen to a generated value that the change log and the app's event both mark as system`() {
        assumeRecordedState(otelSdkMode)
        val home = Robolectric.buildActivity(HomeActivity::class.java)
        testRule.runTest(
            persistedRemoteConfig = screenConfig,
            testCaseAction = {
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    activitiesAndActions = listOf(home to {}),
                )
            },
            assertAction = {
                val screens = getSessionEnvelopes(1).single().changeLog().events.orEmpty()
                    .filter { it.name == "emb-state-screen-automatic" }
                assertEquals(listOf(home.get().localClassName, "Backgrounded"), screens.map { it.attributes.value(AppStateKeys.NEW_VALUE) })
                assertNull("a screen the app named is not generated", screens[0].attributes.value(AppStateKeys.NEW_VALUE_TYPE))
                assertEquals(AppStateKeys.SYSTEM, screens[1].attributes.value(AppStateKeys.NEW_VALUE_TYPE))
            },
            otelExportAssertion = {
                val changes = awaitLogs(2) {
                    it.eventName == AppStateKeys.CHANGE_EVENT && it.str(AppStateKeys.NAME) == "screen-automatic" &&
                        it.str(AppStateKeys.NEW_VALUE) != "Initializing"
                }
                // the first screen replaces the generated starting value, and the background replaces that screen
                assertEquals("Initializing", changes[0].str(AppStateKeys.PREVIOUS_VALUE))
                assertEquals(AppStateKeys.SYSTEM, changes[0].str(AppStateKeys.PREVIOUS_VALUE_TYPE))
                assertNull(changes[0].str(AppStateKeys.NEW_VALUE_TYPE))
                assertEquals(home.get().localClassName, changes[1].str(AppStateKeys.PREVIOUS_VALUE))
                assertNull(changes[1].str(AppStateKeys.PREVIOUS_VALUE_TYPE))
                assertEquals("Backgrounded", changes[1].str(AppStateKeys.NEW_VALUE))
                assertEquals(AppStateKeys.SYSTEM, changes[1].str(AppStateKeys.NEW_VALUE_TYPE))
            },
        )
    }

    @Test
    fun `a screen change carries frame counts for the screen that was exited`() {
        assumeRecordedState(otelSdkMode)
        val home = Robolectric.buildActivity(HomeActivity::class.java)
        val settings = Robolectric.buildActivity(SettingsActivity::class.java)
        testRule.runTest(
            persistedRemoteConfig = screenConfig,
            testCaseAction = {
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    activitiesAndActions = listOf(
                        // the 45ms frame spans 3 vsyncs, 2 dropped; expected 1 + 1 + 3 = 5
                        home to { home.get().renderFrames(5, 5, 45) },
                        settings to { settings.get().renderFrames(5) },
                    ),
                )
            },
            assertAction = {
                val screens = getSessionEnvelopes(1).single().changeLog().events.orEmpty()
                    .filter { it.name == "emb-state-screen-automatic" }
                assertEquals(
                    listOf(home.get().localClassName, settings.get().localClassName, "Backgrounded"),
                    screens.map { it.attributes.value(AppStateKeys.NEW_VALUE) },
                )
                // the change to Settings leaves Home
                assertEquals("2", screens[1].attributes.value(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES))
                assertEquals("5", screens[1].attributes.value(EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES))
                // the change to Backgrounded leaves Settings
                assertEquals("0", screens[2].attributes.value(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES))
                assertEquals("1", screens[2].attributes.value(EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES))
                // entering a screen from nothing carries none
                assertNull(screens[0].attributes.value(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES))
            },
            otelExportAssertion = {
                val changes = awaitLogs(3) {
                    it.eventName == AppStateKeys.CHANGE_EVENT && it.str(AppStateKeys.NAME) == "screen-automatic" &&
                        it.str(AppStateKeys.NEW_VALUE) != "Initializing"
                }
                assertEquals("2", changes[1].attributes.get(AttributeKey.stringKey(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES)))
            },
        )
    }

    @Test
    fun `a screen name reported by a hosted SDK is listed and stamped as given and the latest screen wins`() {
        assumeRecordedState(otelSdkMode)
        val hostedName = "OrderActivity/12345"
        val home = Robolectric.buildActivity(HomeActivity::class.java)
        val settings = Robolectric.buildActivity(SettingsActivity::class.java)
        var hostedTimeMs = 0L
        testRule.runTest(
            persistedRemoteConfig = screenConfig,
            testCaseAction = {
                val hosted = EmbraceInternalApi.internalInterface
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    activitiesAndActions = listOf(
                        home to {
                            clock.tick(5)
                            hostedTimeMs = clock.now()
                            hosted.reportStateValue("screen-automatic", hostedName, hostedTimeMs)
                            embrace.logInfo("after hosted report")
                            hosted.reportStateValue("no-such-state", "x", clock.now())
                            hosted.reportStateValue("network", "wifi", clock.now())
                            embrace.logInfo("after refused reports")
                        },
                        settings to { embrace.logInfo("after native change") },
                    ),
                )
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val screens = changeLog.listedChanges().filter { it.name == "screen-automatic" }
                assertEquals(
                    listOf(home.get().localClassName, hostedName, settings.get().localClassName, "Backgrounded"),
                    screens.map { it.value },
                )
                assertEquals(hostedTimeMs * 1_000_000L, screens[1].timeNanos)
                assertEquals(emptyList<String>(), changeLog.listedChanges().filter { it.name == "network" }.map { it.value })

                val logs = getDeliveredLogs(3) { it.body?.startsWith("after ") == true }.associateBy { it.body }
                val afterHosted = checkNotNull(logs["after hosted report"])
                val afterRefused = checkNotNull(logs["after refused reports"])
                val afterNative = checkNotNull(logs["after native change"])
                val hostedStamp = unpack(checkNotNull(afterHosted.attr(AppStateKeys.PACKED)))
                assertEquals(hostedName to false, hostedStamp["screen-automatic"])
                assertEquals(screens[1].seq, checkNotNull(afterHosted.attr(AppStateKeys.SEQ)).toLong())
                assertEquals(afterHosted.attr(AppStateKeys.PACKED), afterRefused.attr(AppStateKeys.PACKED))
                assertEquals(afterHosted.attr(AppStateKeys.SEQ), afterRefused.attr(AppStateKeys.SEQ))
                assertEquals(
                    settings.get().localClassName to false,
                    unpack(checkNotNull(afterNative.attr(AppStateKeys.PACKED)))["screen-automatic"],
                )
            },
        )
    }

    private fun Activity.renderFrames(vararg durationsMs: Long) {
        durationsMs.forEach { durationMs ->
            val frame = FrameMetricsBuilder()
                .setMetric(FrameMetrics.DRAW_DURATION, durationMs * 1_000_000L)
                .build()
            shadowOf(window).reportOnFrameMetricsAvailable(frame)
        }
    }

    class HomeActivity : Activity()
    class SettingsActivity : Activity()

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
