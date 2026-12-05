package io.embrace.android.embracesdk.testcases.features.state

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testcases.features.state.TestV2StateDataSource.Companion.NAME
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * How a change's write to the device and its event for an app's pipeline wait on each other, and on nothing else.
 */
@RunWith(AndroidJUnit4::class)
internal class StateReplayTest : StateV2TestBase() {

    private val changeEvents = CopyOnWriteArrayList<String>()
    private val processor = FakeLogRecordProcessor(onEmitAction = { log ->
        if (log.eventName == "emb.app.state.change") {
            changeEvents.add(log.attributes[NEW_VALUE] as String)
        }
    })

    @Test
    fun `blocked journal write still stamps the next log and span and delays the replay event`() {
        var eventsWhileHeld: List<String> = emptyList()
        var eventsOnceWritten: List<String> = emptyList()
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = { embrace.addLogRecordProcessor(processor) },
            testCaseAction = {
                recordSession {
                    holdWrites()
                    reportTestV2("held")
                    embrace.logInfo("while held")
                    embrace.startSpan("while held").stop()
                    eventsWhileHeld = changeEvents.toList()
                    releaseWrites()
                    eventsOnceWritten = changeEvents.toList()
                }
            },
            assertAction = {
                assertFalse(eventsWhileHeld.contains("held"))
                assertTrue(eventsOnceWritten.contains("held"))

                val envelope = getSingleSessionEnvelope()
                val seq = checkNotNull(envelope.changeLog().changesOf(NAME).single().longAttribute(SEQ))
                val log = allLogs().single { it.body == "while held" }
                assertEquals("held", log.packedValues()[NAME])
                assertEquals(seq, log.seq())
                assertEquals(seq, envelope.spanNamed("while held").longAttribute(SEQ))
            },
        )
    }

    @Test
    fun `replay overflow at 1,000 pending drops the event but the change log keeps the change`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = { embrace.addLogRecordProcessor(processor) },
            testCaseAction = {
                recordSession {
                    holdWrites()
                    repeat(MAX_WAITING + 5) { i -> reportTestV2("value-$i") }
                    releaseWrites()
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val listed = envelope.changeLog().changesOf(NAME).map { checkNotNull(it.attribute(NEW_VALUE)) }
                assertEquals((0 until MAX_WAITING + 5).map { "value-$it" }, listed)
                assertEquals((0 until MAX_WAITING).map { "value-$it" }, changeEvents.filter { it.startsWith("value-") })
                assertEquals("5", envelope.findSessionPartSpan().attribute("emb.private.applied_limit.state_change_event.drop"))
            },
        )
    }

    private fun holdWrites() {
        testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = true
    }

    private fun EmbraceActionInterface.releaseWrites() {
        testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).apply {
            runCurrentlyBlocked()
            blockingMode = false
        }
        clock.tick()
    }

    private fun EmbracePayloadAssertionInterface.allLogs(): List<Log> = getLogEnvelopes(1).flatMap { it.data.logs.orEmpty() }

    private companion object {
        const val SEQ = "emb.app.state.seq"
        const val NEW_VALUE = "emb.app.state.new_value"
        const val MAX_WAITING = 1000
    }
}
