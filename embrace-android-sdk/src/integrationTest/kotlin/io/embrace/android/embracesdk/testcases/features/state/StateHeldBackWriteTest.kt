package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.kotlin.logging.data.LogRecordData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Logs and spans read state from memory, so a change is used before the device holds it. Only the events replayed to the
 * app follow what the device holds.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateHeldBackWriteTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = FAKED_WORKERS).apply {
            FAKED_WORKERS.forEach { getFakedWorkerExecutor(it).blockingMode = false }
        }
    }

    private val appLogs = RecordingAppLogExporter()
    private val appSpans = RecordingAppSpanExporter()

    @Test
    fun `while a change's write is held back, the next log and span already reflect it but its replay event is not emitted yet`() {
        var loggedSeq: Long? = null
        var spanSeq: Long? = null
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(appLogs)
                embrace.addSpanExporter(appSpans)
            },
            testCaseAction = {
                recordSession {
                    val persistence = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                    persistence.blockingMode = true
                    val checkout = eventBus.declareState(CHECKOUT_STATE)
                    eventBus.updateState(checkout, HELD_VALUE, clock.tick(10))
                    clock.tick(1)
                    embrace.logInfo(LOG_BODY)
                    embrace.startSpan(SPAN_NAME)?.stop()

                    val record = appLogs.await(1) { it.body == LOG_BODY }.single()
                    assertEquals(HELD_VALUE, record.attributes[StateAttributeKeys.VALUE_PREFIX + CHECKOUT_STATE]?.toString())
                    loggedSeq = record.attributes[StateAttributeKeys.SEQ] as Long
                    spanSeq = appSpans.awaitSpan(SPAN_NAME).attributes[StateAttributeKeys.SEQ] as Long
                    assertEquals(emptyList<LogRecordData>(), appLogs.all().filter { it.isChangeOf(CHECKOUT_STATE) })

                    // releasing the worker writes the change, and only then is its event handed to the app
                    persistence.blockingMode = false
                    appLogs.await(1) { it.isChangeOf(CHECKOUT_STATE) }
                }
            },
            assertAction = {
                val changeSeq = getSingleSessionEnvelope().seqOfChange(CHECKOUT_STATE, HELD_VALUE)
                assertTrue("$loggedSeq < $changeSeq", checkNotNull(loggedSeq) >= changeSeq)
                assertTrue("$spanSeq < $changeSeq", checkNotNull(spanSeq) >= changeSeq)
            },
        )
    }

    private fun LogRecordData.isChangeOf(state: String): Boolean =
        eventName == StateAttributeKeys.CHANGE_EVENT_NAME && attributes[StateAttributeKeys.NAME]?.toString() == state

    private companion object {
        const val CHECKOUT_STATE = "checkout"
        const val HELD_VALUE = "held"
        const val LOG_BODY = "after the change"
        const val SPAN_NAME = "after-the-change"
        val FAKED_WORKERS = listOf(
            Worker.Background.NonIoRegWorker,
            Worker.Background.StateReplayWorker,
            Worker.Background.SessionPersistenceWorker,
        )
    }
}
