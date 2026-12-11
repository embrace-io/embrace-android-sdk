package io.embrace.android.embracesdk.testcases.features

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.assertMatches
import io.embrace.android.embracesdk.assertions.assertStateTransition
import io.embrace.android.embracesdk.assertions.findSpanOfType
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.instrumentation.powersave.PowerStateDataSource
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.getStateSpan
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowPowerManager

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class LowPowerFeatureTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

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
    fun `low power feature`() {
        val tickTimeMs = 3000L
        var startTimeMs: Long = 0

        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(powerSaveCapture = true)),
            testCaseAction = {
                startTimeMs = recordSession {
                    setPowerSaveMode(true)
                    clock.tick(tickTimeMs)
                    setPowerSaveMode(false)
                }.actionTimeMs
            },
            assertAction = {
                val message = getSingleSessionEnvelope()
                val span = message.findSpanOfType(EmbType.System.LowPower)
                span.attributes?.assertMatches(
                    mapOf(
                        "emb.type" to "sys.low_power"
                    )
                )
                assertEquals("emb-device-low-power", span.name)
                assertEquals(startTimeMs, span.startTimeNanos?.nanosToMillis())
                assertEquals(startTimeMs + tickTimeMs, span.endTimeNanos?.nanosToMillis())
            },
            otelExportAssertion = {
                val spans = awaitSpansWithType(1, EmbType.System.LowPower)
                assertSpansMatchGoldenFile(spans, "system-low-power-export.json")
            }
        )
    }

    @Test
    fun `power state feature`() {
        val transitions: MutableList<Pair<Long, SchemaType.PowerState.PowerMode>> = mutableListOf()
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = false,
                    powerSaveCapture = true
                )
            ),
            testCaseAction = {
                recordSession {
                    setPowerSaveMode(true)
                    transitions.add(Pair(clock.now(), SchemaType.PowerState.PowerMode.Low))
                    clock.tick(10000L)
                    setPowerSaveMode(false)
                    transitions.add(Pair(clock.now(), SchemaType.PowerState.PowerMode.Normal))
                }
            },
            assertAction = {
                val message = getSingleSessionEnvelope()
                val sessionPartSpan = checkNotNull(message.getSessionPartSpan())
                with(checkNotNull(message.getStateSpan("emb-state-power"))) {
                    assertEquals(transitions[0].first, checkNotNull(startTimeNanos).nanosToMillis())
                    assertEquals(sessionPartSpan.endTimeNanos, endTimeNanos)
                    with(checkNotNull(events)) {
                        assertEquals(2, size)
                        repeat(size) { i ->
                            this[i].assertStateTransition(
                                timestampMs = transitions[i].first,
                                newStateValue = transitions[i].second,
                            )
                        }
                    }
                }
            }
        )
    }

    @Test
    fun `power state disabled by feature flag`() {
        var throwable: Throwable? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    powerSaveCapture = false
                )
            ),
            testCaseAction = {
                try {
                    findDataSource<PowerStateDataSource>()
                } catch (e: IllegalStateException) {
                    throwable = e
                }
                recordSession {
                    setPowerSaveMode(true)
                }
            },
            assertAction = {
                assertNull(getSingleSessionEnvelope().getStateSpan("emb-state-power"))
                assertTrue(throwable is IllegalStateException)
            }
        )
    }

    private fun setPowerSaveMode(powerSaveModeEnabled: Boolean) {
        shadowPowerManager.setIsPowerSaveMode(powerSaveModeEnabled)
        application.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        shadowMainLooper.idle()
        testRule.setup.awaitUserSessionEvents()
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
