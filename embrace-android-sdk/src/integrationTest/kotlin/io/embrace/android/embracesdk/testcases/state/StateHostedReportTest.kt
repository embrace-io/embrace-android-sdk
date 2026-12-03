package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.findChangeLog
import io.embrace.android.embracesdk.testframework.assertions.listedValuesOf
import io.embrace.android.embracesdk.testframework.assertions.packedValues
import io.embrace.android.embracesdk.testframework.assertions.stateRecorderRemoteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A hosted SDK reporting the value of a state through the internal interface.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateHostedReportTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR)

    @Test
    fun `hosted value is recorded at its timestamp and either layer can overwrite it`() {
        var reportedAt = 0L
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    reportedAt = clock.now()
                    clock.tick(250)
                    EmbraceInternalApi.internalInterface.reportState("test", "hosted", reportedAt)
                    embrace.logInfo("after-hosted")
                    // the data source's own report after it is a change, and so is the hosted one after that
                    findDataSource<TestStateDataSource>().onStateChange("own", clock.now())
                    EmbraceInternalApi.internalInterface.reportState("test", "hosted", clock.now())
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.findChangeLog()

                assertEquals(listOf("hosted", "own", "hosted"), changeLog.listedValuesOf("test"))
                val event = checkNotNull(changeLog.events).first { it.name == "emb-state-test" }
                assertEquals(reportedAt.millisToNanos(), event.timestampNanos)
                assertNull(event.attribute("emb.app.state.new_value_type"))
                assertEquals("hosted", getSingleLogEnvelope().getLastLog().packedValues()["test"])
                // api usage is tracked per call regardless of the outcome
                assertEquals("2", envelope.findSessionPartSpan().attribute("emb.usage.report_state"))
            },
        )
    }

    @Test
    fun `invalid hosted reports are ignored and counted by kind`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    with(EmbraceInternalApi.internalInterface) {
                        reportState("nothing-declared-this", "value", clock.now())
                        reportState(null, "value", clock.now())
                        reportState("network", "hosted", clock.now())
                        reportState("test", "", clock.now())
                        reportState("test", null, clock.now())
                        reportState("test", TestStateDataSource.REFUSED_HOSTED_PREFIX + "refused", clock.now())
                        reportState("test", "out-of-range", clock.now() + 1)
                    }
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.findChangeLog()
                val log = getSingleLogEnvelope().getLastLog()

                assertEquals(emptyList<String?>(), changeLog.listedValuesOf("test"))
                assertEquals(emptyList<String?>(), changeLog.listedValuesOf("network"))
                assertEquals("UNKNOWN", log.packedValues()["test"])
                assertNull(log.packedValues()["nothing-declared-this"])

                with(envelope.findSessionPartSpan()) {
                    assertEquals("3", attribute("emb.private.applied_limit.state_undeclared_update.drop"))
                    assertEquals("3", attribute("emb.private.applied_limit.state_hosted_value.drop"))
                    assertEquals("1", attribute("emb.private.applied_limit.state_change_time.drop"))
                }
            },
        )
    }

    @Test
    fun `high-cardinality screen names are not rejected`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "/users/8271645/orders/99", clock.now())
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                // pins the lack of cardinality validation: fails once screen names are validated
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                assertTrue(changeLog.listedValuesOf("screen-automatic").contains("/users/8271645/orders/99"))
                assertEquals("/users/8271645/orders/99", getSingleLogEnvelope().getLastLog().packedValues()["screen-automatic"])
            },
        )
    }
}
