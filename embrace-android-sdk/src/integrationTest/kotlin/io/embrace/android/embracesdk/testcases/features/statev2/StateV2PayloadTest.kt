package io.embrace.android.embracesdk.testcases.features.statev2

import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.MessageDigest

/**
 * What a session part's payload and its logs carry of state when the second version of state capture runs.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2PayloadTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) { stateV2Setup() }

    private val placeholder = TestStateValue.SystemValue("placeholder")

    @Test
    fun `a part carries one change log with its opening values and every change in sequence order`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val source = findDataSource<TestStateDataSource>()
                    source.onStateChange("a", clock.now())
                    clock.tick(10)
                    source.onStateChange("b", clock.now())
                    source.onStateChange(placeholder, clock.now())
                    embrace.logInfo("after the changes")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.requireChangeLog()
                assertTrue(part.data.spans.orEmpty().none { it.name?.startsWith("emb-state-") == true })
                assertEquals("state", changeLog.attr("emb.type"))
                assertEquals("true", changeLog.attr("emb.private"))
                val sessionSpan = checkNotNull(part.getSessionPartSpan())
                assertEquals(sessionSpan.startTimeNanos, changeLog.startTimeNanos)
                assertEquals(sessionSpan.endTimeNanos, changeLog.endTimeNanos)
                assertEquals(Span.Status.UNSET, changeLog.status)

                val events = changeLog.stateEvents().filter { it.name == "emb-state-test" }
                assertEquals(listOf("a", "b", placeholder.toString()), events.map { it.attr(StateAttributes.NEW_VALUE) })
                assertEquals("system", events.last().attr(StateAttributes.NEW_VALUE_TYPE))
                val numbers = changeLog.stateEvents().map { it.seq() }
                assertEquals(numbers.sorted(), numbers)
                assertEquals(numbers.distinct(), numbers)

                val partId = checkNotNull(sessionSpan.attr("emb.session_part_id"))
                // worked out here independently: SHA-256 over "states:" and the part id, first 16 bytes and next 8
                val digest = MessageDigest.getInstance("SHA-256").digest("states:$partId".toByteArray(Charsets.UTF_8))
                val hex = digest.joinToString("") { "%02x".format(it) }
                assertEquals(hex.substring(0, 32), changeLog.traceId)
                assertEquals(hex.substring(32, 48), changeLog.spanId)
                assertTrue(partId.matches(Regex("[0-9A-F]{32}")))
                assertEquals(partId, changeLog.attr("emb.session_part_id"))
                assertNotNull(changeLog.attr("emb.process_identifier"))

                val log = getSingleLogEnvelope().getLastLog()
                val packed = checkNotNull(log.attr(StateAttributes.PACKED))
                val seq = checkNotNull(log.attr(StateAttributes.SEQ)).toLong()
                assertEquals(changeLog.valuesAt(seq), unpack(packed))
                assertTrue(packed.contains("test~"))
                assertNull(log.attr("emb.state.test"))
            },
        )
    }

    @Test
    fun `with the switch off a part is what it is without the second version`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(pct = 0f),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    embrace.logInfo("hello")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertNull(part.changeLog())
                assertTrue(part.data.spans.orEmpty().any { it.name == "emb-state-test" })
                val log = getSingleLogEnvelope().getLastLog()
                assertTrue(log.attributes.orEmpty().none { it.key?.startsWith(StateAttributes.STEM) == true })
                assertEquals("a", log.attr("emb.state.test"))
                assertTrue(part.data.spans.orEmpty().all { span -> span.attributes.orEmpty().none { it.key?.startsWith(StateAttributes.STEM) == true } })
                assertEquals(EmbType.State.value, part.data.spans.orEmpty().first { it.name == "emb-state-test" }.attr("emb.type"))
            },
        )
    }
}
