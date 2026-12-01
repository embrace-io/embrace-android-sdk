package io.embrace.android.embracesdk.testcases.features.state

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.view.FrameMetrics
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectionType
import io.embrace.android.embracesdk.internal.state.StateChannels
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.FrameMetricsBuilder
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowPowerManager
import java.util.concurrent.ConcurrentHashMap

/**
 * The network, power and screen states as their own data sources report them when state is captured through the recorder.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateRecorderPlatformStatesTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(
        otelSdkMode = OtelSdkMode.REGULAR,
        embraceSetupInterfaceSupplier = {
            EmbraceSetupInterface(workersToFake = INLINE_WORKERS, simulatedSdkInt = Build.VERSION_CODES.R).apply {
                INLINE_WORKERS.forEach { getFakedWorkerExecutor(it).blockingMode = false }
            }
        },
    )

    private val remoteConfig = RECORDER_ON.copy(pctNavigationStateCaptureEnabled = 100.0f, pctSmoothnessEnabled = 100.0f)
    private val instrumentedConfig = FakeInstrumentedConfig(
        enabledFeatures = FakeEnabledFeatureConfig(powerSaveCapture = true, networkConnectivityCapture = true),
    )

    private lateinit var application: Application
    private lateinit var shadowPowerManager: ShadowPowerManager
    private lateinit var shadowMainLooper: ShadowLooper

    @Before
    fun setup() {
        application = ApplicationProvider.getApplicationContext() as Application
        shadowPowerManager = Shadows.shadowOf(application.getSystemService(Context.POWER_SERVICE) as PowerManager)
        shadowMainLooper = Shadows.shadowOf(Looper.getMainLooper())
    }

    @Test
    fun `declarations of network, power and screen-automatic have the expected changeLimit and attributeKeys`() {
        val declarations = ConcurrentHashMap<String, StateDeclaration>()
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = remoteConfig,
            testCaseAction = {
                eventBus.addHandler(StateChannels.UPDATE) { declarations[it.declaration.name] = it.declaration }
                recordSession {
                    simulateConnectionTypeChange(ConnectionType.WAN, true)
                    simulateConnectionTypeChange(ConnectionType.WIFI, true)
                    setPowerSaveMode(true)
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "Home", clock.now())
                }
            },
            assertAction = {
                getSingleSessionEnvelope()
                with(declarations.getValue("network")) {
                    assertEquals(100, changeLimit)
                    assertEquals(emptyList<String>(), attributeKeys)
                }
                with(declarations.getValue("power")) {
                    assertEquals(100, changeLimit)
                    assertEquals(emptyList<String>(), attributeKeys)
                }
                with(declarations.getValue("screen-automatic")) {
                    assertEquals(1000, changeLimit)
                    assertEquals(listOf("smoothness.dropped_frames", "smoothness.expected_frames"), attributeKeys)
                }
            },
        )
    }

    @Test
    fun `power state starts as normal, becomes low in power save mode, and emb-device-low-power is still recorded`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = remoteConfig,
            testCaseAction = {
                recordSession {
                    embrace.logInfo("at-start")
                    setPowerSaveMode(true)
                    embrace.logInfo("saving-power")
                    clock.tick(1_000)
                    setPowerSaveMode(false)
                }
            },
            assertAction = {
                val logs = checkNotNull(getSingleLogEnvelope().data.logs)
                assertEquals("normal", logs.single { it.body == "at-start" }.stateValues()["power"])
                assertEquals("low", logs.single { it.body == "saving-power" }.stateValues()["power"])

                val part = getSingleSessionEnvelope()
                assertEquals(listOf<String?>("low", "normal"), part.changeLog().eventsOf("power").map { it["emb.app.state.new_value"] })
                assertEquals(1, part.findSpansOfType(EmbType.System.LowPower).size)
            },
        )
    }

    @Test
    fun `leaving an activity adds smoothness dropped and expected frame attributes to the screen change event`() {
        val activities = listOf(
            Robolectric.buildActivity(FirstActivity::class.java),
            Robolectric.buildActivity(SecondActivity::class.java),
            Robolectric.buildActivity(ThirdActivity::class.java),
        )
        testRule.runTest(
            persistedRemoteConfig = remoteConfig,
            testCaseAction = {
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    activitiesAndActions = listOf(
                        // a 45ms frame spans three 16.67ms vsync intervals: 2 dropped, and 1 + 1 + 3 = 5 expected
                        activities[0] to { activities[0].get().renderFrames(5, 5, 45) },
                        activities[1] to { activities[1].get().renderFrames(5) },
                        activities[2] to { activities[2].get().renderFrames(60) },
                    ),
                )
            },
            assertAction = {
                val screenChanges = getSessionEnvelopes(1).single().changeLog().eventsOf("screen-automatic")
                val counts = screenChanges
                    .filter { it.containsKey("smoothness.expected_frames") }
                    .map { it["smoothness.dropped_frames"] to it["smoothness.expected_frames"] }

                // events for leaving FirstActivity and then SecondActivity; attribute values are strings
                assertEquals(listOf<Pair<String?, String?>>("2" to "5", "0" to "1"), counts.take(2))
                assertTrue(counts.size >= 2)
            },
        )
    }

    private fun setPowerSaveMode(powerSaveModeEnabled: Boolean) {
        shadowPowerManager.setIsPowerSaveMode(powerSaveModeEnabled)
        application.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        shadowMainLooper.idle()
    }

    /**
     * Delivers one frame for each entry to the activity's frame metrics listeners, each taking that many milliseconds to draw.
     */
    private fun Activity.renderFrames(vararg durationsMs: Long) {
        durationsMs.forEach { durationMs ->
            val frame = FrameMetricsBuilder()
                .setMetric(FrameMetrics.DRAW_DURATION, durationMs * 1_000_000L)
                .build()
            shadowOf(window).reportOnFrameMetricsAvailable(frame)
        }
    }

    class FirstActivity : Activity()
    class SecondActivity : Activity()
    class ThirdActivity : Activity()
}
