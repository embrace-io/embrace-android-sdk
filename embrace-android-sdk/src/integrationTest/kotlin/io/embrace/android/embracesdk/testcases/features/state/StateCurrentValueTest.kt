package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.toStringMap
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class StateCurrentValueTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule()

    @Test
    fun `the log, span and part after a change all read the new value`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("checkout", clock.now())
                    embrace.logInfo("after change")
                    embrace.startSpan("after change")?.stop()
                }
                recordSession()
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2)
                val change = first.stateChangeLog().stateChanges("test").single { it.newValue() == "checkout" }
                val log = getSingleLogEnvelope().getLogs { it.body == "after change" }.single()
                assertEquals("checkout", log.stampedValues()["test"])
                assertEquals(change.seq(), log.stampedSeq())

                val span = first.data.spans.orEmpty().single { it.name == "after change" }
                assertEquals(change.seq(), span.linkedSeq())

                assertEquals("checkout", second.stateChangeLog().initialValues()["test"])
            },
        )
    }

    @Test
    fun `once a data source has started, each log is stamped with a value for its state`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                embrace.logInfo("before any part")
                recordSession {
                    embrace.logInfo("in part")
                }
            },
            assertAction = {
                val logs = getSingleLogEnvelope().data.logs.orEmpty()
                listOf("before any part", "in part").forEach { body ->
                    val stamped = logs.single { it.body == body }.stampedValues()
                    assertTrue("$body: $stamped", stamped.keys.containsAll(SDK_STATES))
                }
                assertEquals("UNKNOWN", logs.single { it.body == "before any part" }.stampedValues()["test"])

                val changeLog = getSingleSessionEnvelope().stateChangeLog()
                SDK_STATES.forEach { name ->
                    assertTrue(name, changeLog.initialValues().containsKey(name) || changeLog.stateChanges(name).isNotEmpty())
                }
            },
        )
    }

    @Test
    fun `a value the SDK generated carries a marker, unlike the network's value`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                embrace.logInfo("before any screen")
                recordSession()
            },
            assertAction = {
                val log = getSingleLogEnvelope().data.logs.orEmpty().single { it.body == "before any screen" }
                val entries = unpackStamp(checkNotNull(log.attribute(StateAttributeKeys.PACKED)))
                assertTrue(entries.single { it.first == "screen-automatic" }.third)
                assertTrue(checkNotNull(log.attribute(StateAttributeKeys.PACKED)).contains("screen-automatic~"))
                assertTrue(!entries.single { it.first == "network" }.third)

                val changeLog = getSingleSessionEnvelope().stateChangeLog()
                val screenTypes = changeLog.stateChanges("screen-automatic").map { it.attribute(StateAttributeKeys.NEW_VALUE_TYPE) }
                assertTrue("$screenTypes", screenTypes.contains(StateAttributeKeys.SYSTEM_VALUE_TYPE))
                assertTrue("$screenTypes", screenTypes.contains(null))
                changeLog.stateChanges("network").forEach { assertNull(it.attribute(StateAttributeKeys.NEW_VALUE_TYPE)) }
            },
            otelExportAssertion = {
                val exported = awaitLogs(1) { it.bodyText() == "before any screen" }.single().attributes.toStringMap()
                assertEquals(StateAttributeKeys.SYSTEM_VALUE_TYPE, exported[StateAttributeKeys.VALUE_TYPE_PREFIX + "screen-automatic"])
                assertTrue(exported.containsKey(StateAttributeKeys.VALUE_PREFIX + "network"))
                assertNull(exported[StateAttributeKeys.VALUE_TYPE_PREFIX + "network"])
            },
        )
    }

    @Test
    fun `a value holding the packed form's separators reads back whole`() {
        val value = "a;b=c~d\\e"
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange(value, clock.now())
                    embrace.logInfo("separators")
                }
            },
            assertAction = {
                val log: Log = getSingleLogEnvelope().getLogs { it.body == "separators" }.single()
                assertTrue(checkNotNull(log.attribute(StateAttributeKeys.PACKED)).contains("test=a\\;b\\=c\\~d\\\\e"))
                assertEquals(value, log.stampedValues()["test"])
                assertEquals(value, getSingleSessionEnvelope().stateChangeLog().stateChanges("test").last().newValue())
            },
        )
    }

    private companion object {
        val SDK_STATES = setOf("test", "lazy-init", "screen-automatic", "network", "power")
    }
}
