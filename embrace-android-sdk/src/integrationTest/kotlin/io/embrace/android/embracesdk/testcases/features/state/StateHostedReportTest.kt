package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateDropCount
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class StateHostedReportTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule()

    @Test
    fun `a hosted report becomes a change at the time it gives and the next log reads it`() {
        var reportedAtMs = 0L
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    reportedAtMs = clock.now()
                    clock.tick(100)
                    EmbraceInternalApi.internalInterface.reportState("test", "from the hosted layer", reportedAtMs)
                    embrace.logInfo("after the hosted report")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val change = envelope.stateChangeLog().stateChanges("test").single { it.newValue() == "from the hosted layer" }
                assertEquals(reportedAtMs, checkNotNull(change.timestampNanos).nanosToMillis())
                assertNull(change.attribute(StateAttributeKeys.NEW_VALUE_TYPE))

                val log = getSingleLogEnvelope().getLogs { it.body == "after the hosted report" }.single()
                assertEquals("from the hosted layer", log.stampedValues()["test"])
                assertEquals("1", envelope.findSessionPartSpan().attribute(REPORT_STATE_USAGE))
            },
        )
    }

    @Test
    fun `the most recent report of a state wins whether native code or a hosted SDK sent it`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val dataSource = findDataSource<TestStateDataSource>()
                    dataSource.onStateChange("native", clock.now())
                    EmbraceInternalApi.internalInterface.reportState("test", "hosted", clock.now())
                    embrace.logInfo("after the hosted report")
                    dataSource.onStateChange("native again", clock.now())
                    embrace.logInfo("after the native report")
                }
            },
            assertAction = {
                val values = getSingleSessionEnvelope().stateChangeLog().stateChanges("test").map { it.newValue() }
                assertEquals(listOf("native", "hosted", "native again"), values)
                val logs = getSingleLogEnvelope().data.logs.orEmpty()
                assertEquals("hosted", logs.single { it.body == "after the hosted report" }.stampedValues()["test"])
                assertEquals("native again", logs.single { it.body == "after the native report" }.stampedValues()["test"])
            },
        )
    }

    @Test
    fun `hosted reports that cannot become a change leave every state as it was and are counted by reason`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val hosted = EmbraceInternalApi.internalInterface
                    hosted.reportState("not-declared", "anything", clock.now())
                    hosted.reportState("network", "wifi", clock.now())
                    hosted.reportState("test", "", clock.now())
                    hosted.reportState("test", TestStateDataSource.REFUSED_HOSTED_TEXT, clock.now())
                    hosted.reportState("test", "from the future", clock.now() + 60_000)
                    embrace.logInfo("after the refused reports")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.stateChangeLog()
                assertTrue(changeLog.stateChanges("test").isEmpty())
                assertTrue(changeLog.stateChanges("network").none { it.newValue() == "wifi" })
                assertTrue(changeLog.stateChanges("not-declared").isEmpty())

                val stamped = getSingleLogEnvelope().getLogs { it.body == "after the refused reports" }.single().stampedValues()
                assertEquals("UNKNOWN", stamped["test"])
                assertTrue(stamped["network"] != "wifi")
                assertTrue(!stamped.containsKey("not-declared"))

                val partSpan = envelope.findSessionPartSpan()
                assertEquals(2, partSpan.droppedCount(StateDropCount.UNDECLARED_UPDATE.telemetryName))
                assertEquals(2, partSpan.droppedCount(StateDropCount.HOSTED_VALUE.telemetryName))
                assertEquals(1, partSpan.droppedCount(StateDropCount.CHANGE_TIME.telemetryName))
                assertEquals("5", partSpan.attribute(REPORT_STATE_USAGE))
            },
        )
    }

    @Test
    fun `a null name or value from a bridge throws nothing and is counted as an empty one is`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val hosted = EmbraceInternalApi.internalInterface
                    hosted.reportState(null, "anything", clock.now())
                    hosted.reportState("test", null, clock.now())
                    embrace.logInfo("after the null reports")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                assertTrue(envelope.stateChangeLog().stateChanges("test").isEmpty())
                val stamped = getSingleLogEnvelope().getLogs { it.body == "after the null reports" }.single().stampedValues()
                assertEquals("UNKNOWN", stamped["test"])

                val partSpan = envelope.findSessionPartSpan()
                assertEquals(1, partSpan.droppedCount(StateDropCount.UNDECLARED_UPDATE.telemetryName))
                assertEquals(1, partSpan.droppedCount(StateDropCount.HOSTED_VALUE.telemetryName))
                assertEquals("2", partSpan.attribute(REPORT_STATE_USAGE))
            },
        )
    }

    @Test
    fun `a hosted report adds no usage count when the second version is disabled`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100.0f),
            testCaseAction = {
                recordSession {
                    EmbraceInternalApi.internalInterface.reportState("test", "from the hosted layer", clock.now())
                }
            },
            assertAction = {
                val partSpan = getSingleSessionEnvelope().findSessionPartSpan()
                assertNull(partSpan.attribute(REPORT_STATE_USAGE))
                assertTrue(partSpan.attributes.keysUnder(StateAttributeKeys.STEM).isEmpty())
            },
        )
    }

    @Test
    fun `a screen name holding an id is kept as it was given`() {
        val screenName = "orders/8f3c2a91-0b7d-4e55"
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", screenName, clock.now())
                    embrace.logInfo("on a screen named with an id")
                }
            },
            assertAction = {
                val changes = getSingleSessionEnvelope().stateChangeLog().stateChanges("screen-automatic")
                assertTrue(changes.any { it.newValue() == screenName })
                val log = getSingleLogEnvelope().getLogs { it.body == "on a screen named with an id" }.single()
                assertEquals(screenName, log.stampedValues()["screen-automatic"])
            },
        )
    }

    private companion object {
        const val REPORT_STATE_USAGE = "emb.usage.report_state"
    }
}
