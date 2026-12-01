package io.embrace.android.embracesdk.testcases.features.statev2

import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.fakes.StressStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectionType
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.NavigationState.Screen
import io.embrace.android.embracesdk.internal.instrumentation.navigation.NavigationStateDataSource
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateBus
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Collections

/**
 * Gating of the second version of state capture, and the hosted reporting call.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2ConfigAndHostedTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) { stateV2Setup() }

    private fun EmbracePayloadAssertionInterface.assertNoV2() {
        val part = getSingleSessionEnvelope()
        assertNull(part.changeLog())
        assertTrue(part.data.spans.orEmpty().any { it.name == "emb-state-test" })
        val log = getSingleLogEnvelope().getLastLog()
        assertTrue(log.attributes.orEmpty().none { it.key?.startsWith(StateAttributes.STEM) == true })
    }

    private fun EmbraceActionInterface.sessionWithAChangeAndALog() {
        recordSession {
            findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
            embrace.logInfo("hello")
        }
    }

    @Test
    fun `it is off when the remote config does not mention it`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100f),
            testCaseAction = { sessionWithAChangeAndALog() },
            assertAction = { assertNoV2() },
        )
    }

    @Test
    fun `it does nothing when state capture itself is switched off`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig().copy(pctStateCaptureEnabledV2 = 0f),
            testCaseAction = {
                recordSession {
                    embrace.logInfo("hello")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertNull(part.changeLog())
                assertTrue(part.data.spans.orEmpty().none { it.name?.startsWith("emb-state") == true })
                assertTrue(getSingleLogEnvelope().getLastLog().attributes.orEmpty().none { it.key?.startsWith(StateAttributes.STEM) == true })
            },
        )
    }

    @Test
    fun `it does nothing without multi-file persistence`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig().copy(pctMultiFilePersistenceEnabled = 0f),
            testCaseAction = { sessionWithAChangeAndALog() },
            assertAction = { assertNoV2() },
        )
    }

    @Test
    fun `a partial rollout is named in the envelope resource only where the feature runs`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(pct = 99.999f),
            testCaseAction = { sessionWithAChangeAndALog() },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertTrue(checkNotNull(part.resource?.extras?.get("pct_rollouts")).split(";").contains("ast"))
                assertTrue(part.changeLog() != null)
            },
        )
    }

    @Test
    fun `a hosted report of the screen becomes a change of the native screen state`() {
        var reportedAt = 0L
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(100)
                    reportedAt = clock.now() - 20
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "CheckoutScreen", reportedAt)
                    embrace.logInfo("after the hosted report")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val event = part.requireChangeLog().stateEvents().single {
                    it.name == "emb-state-screen-automatic" && it.attr(StateAttributes.NEW_VALUE) == "CheckoutScreen"
                }
                assertEquals("CheckoutScreen", event.attr(StateAttributes.NEW_VALUE))
                assertNull(event.attr(StateAttributes.NEW_VALUE_TYPE))
                assertEquals(reportedAt * 1_000_000, event.timestampNanos)
                val packed = checkNotNull(getSingleLogEnvelope().getLastLog().attr(StateAttributes.PACKED))
                assertEquals("CheckoutScreen", unpack(packed)["screen-automatic"])
                assertTrue(packed.contains("screen-automatic=CheckoutScreen"))
                assertEquals("1", checkNotNull(part.getSessionPartSpan()).attr("emb.usage.report_state"))
            },
        )
    }

    @Test
    fun `hosted reports to unknown, closed or rejecting states are ignored and tallied`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val api = EmbraceInternalApi.internalInterface
                    api.reportState("not-a-state", "x", clock.now())
                    api.reportState("network", "wifi", clock.now())
                    api.reportState("stress", "invalid-value", clock.now())
                    api.reportState("stress", "fine", 0)
                    api.reportState("stress", "accepted", clock.now())
                }
                recordSession { }
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val log = parts[0].requireChangeLog()
                val names = log.stateEvents().map { it.name to it.attr(StateAttributes.NEW_VALUE) }
                assertFalse(names.any { it.first == "emb-state-not-a-state" })
                assertFalse(names.contains("emb-state-network" to "wifi"))
                assertFalse(names.any { it.second == "invalid-value" || it.second == "fine" })
                assertTrue(names.contains("emb-state-stress" to "accepted"))
                val counts = checkNotNull(parts[0].getSessionPartSpan())
                assertEquals("2", counts.attr("emb.private.applied_limit.state_undeclared_update.drop"))
                assertEquals("1", counts.attr("emb.private.applied_limit.state_hosted_value.drop"))
                assertEquals("1", counts.attr("emb.private.applied_limit.state_change_time.drop"))
                assertEquals("5", counts.attr("emb.usage.report_state"))
            },
        )
    }

    @Test
    fun `the latest report of the screen stands whichever layer made it`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(10)
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "HostedHome", clock.now())
                    embrace.logInfo("hosted last")
                    clock.tick(10)
                    findDataSource<NavigationStateDataSource>().onStateChange(Screen.Named("NativeDetail"), clock.now())
                    embrace.logInfo("native last")
                    clock.tick(10)
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "HostedCart", clock.now())
                    embrace.logInfo("hosted last again")
                }
            },
            assertAction = {
                val logs = getSingleLogEnvelope().data.logs.orEmpty()
                fun screenOn(body: String) = unpack(checkNotNull(logs.single { it.body == body }.attr(StateAttributes.PACKED)))["screen-automatic"]
                assertEquals("HostedHome", screenOn("hosted last"))
                assertEquals("NativeDetail", screenOn("native last"))
                assertEquals("HostedCart", screenOn("hosted last again"))
            },
        )
    }

    @Test
    fun `hosted reports are ignored and untallied when the feature is disabled`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(pct = 0f),
            testCaseAction = {
                recordSession {
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "Hosted", clock.now())
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertNull(checkNotNull(part.getSessionPartSpan()).attr("emb.usage.report_state"))
                assertNull(part.changeLog())
            },
        )
    }

    @Test
    fun `bus subscribers observe each update sent toward the recorder`() {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                testRule.services.eventBus.addHandler(
                    StateBus.UPDATE,
                    EventHandler<StateUpdate> { seen.add("${it.declaration.name}=${it.value.text}") },
                )
                recordSession {
                    val source = findDataSource<TestStateDataSource>()
                    source.onStateChange("one", clock.now())
                    source.onStateChange("one", clock.now())
                    source.onStateChange("two", clock.now())
                }
            },
            assertAction = {
                val changes = getSingleSessionEnvelope().requireChangeLog().stateEvents()
                    .filter { it.name == "emb-state-test" }
                    .map { "test=${it.attr(StateAttributes.NEW_VALUE)}" }
                assertEquals(changes, seen.filter { it.startsWith("test=") })
            },
        )
    }

    @Test
    fun `undeclared or reserved keys are stripped from a recorded transition`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val source = findDataSource<StressStateDataSource>()
                    source.onStateChange(
                        "busy",
                        clock.now(),
                        mapOf(
                            "stress.detail" to "kept",
                            "undeclared" to "dropped",
                            "emb.app.state.sneaky" to "dropped",
                            "emb.state.sneaky" to "dropped",
                            "emb.app.state.new_value" to "spoofed",
                        ),
                    )
                }
            },
            assertAction = {
                val event = getSingleSessionEnvelope().requireChangeLog().stateEvents().single { it.name == "emb-state-stress" && it.attr(StateAttributes.NEW_VALUE) == "busy" }
                assertEquals("kept", event.attr("stress.detail"))
                assertNull(event.attr("undeclared"))
                assertNull(event.attr("emb.app.state.sneaky"))
                assertNull(event.attr("emb.state.sneaky"))
                assertEquals("busy", event.attr(StateAttributes.NEW_VALUE))
            },
        )
    }

    @Test
    fun `nothing checks that a screen name is a template - a name holding an id is taken as given`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "orders/48151623", clock.now())
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                val packed = checkNotNull(getSingleLogEnvelope().getLastLog().attr(StateAttributes.PACKED))
                assertEquals("orders/48151623", unpack(packed)["screen-automatic"])
            },
        )
    }

    @Test
    fun `the older network status source is still sent beside the network state`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(1000)
                    simulateConnectionTypeChange(ConnectionType.WIFI, true)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertTrue(part.data.spans.orEmpty().any { it.name == "emb-network-status" } ||
                    part.data.spanSnapshots.orEmpty().any { it.name == "emb-network-status" })
                assertTrue(part.requireChangeLog().stateEvents().any { it.name == "emb-state-network" })
            },
        )
    }
}
