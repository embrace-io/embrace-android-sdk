package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeAttributesMutator
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.JournalWriter
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors

internal class StateReplayTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class RecordingLogger : Logger {
        val emitted = mutableListOf<Map<String, Any>>()

        override fun enabled(context: Context?, severityNumber: SeverityNumber?, eventName: String?): Boolean = true

        override fun emit(
            body: Any?,
            eventName: String?,
            timestamp: Long,
            observedTimestamp: Long,
            context: Context?,
            severityNumber: SeverityNumber?,
            severityText: String?,
            exception: Throwable?,
            attributes: (AttributesMutator.() -> Unit)?,
        ) {
            val mutator = FakeAttributesMutator()
            attributes?.invoke(mutator)
            emitted.add(mutator.attributes.toMap() + ("event" to checkNotNull(eventName)))
        }
    }

    @Test
    fun `a journal whose worker refused a record does not hold up the events of later parts`() {
        val clock = FakeClock(1_000)
        val logger = RecordingLogger()
        val worker = fakeBackgroundWorker()
        val replay =
            StateReplay(worker, { logger }, clock, StateCounter { }, FakeErrorHandler(), "process", verbose = false)
        val recorder = StateRecorder(clock, StateCounter { }).also { it.replay = replay }
        val network = StateDeclaration("network", 100, emptyList())
        recorder.onDeclaration(network)
        recorder.onUpdate(StateUpdate(network, StateValue.of("unknown"), clock.now()))

        val shutDown = BackgroundWorker(Executors.newSingleThreadScheduledExecutor().apply { shutdownNow() })
        val refused =
            JournalWriter({ File(folder.root, "a") }, shutDown, StateCounter { }, FakeErrorHandler(), replay::onJournalProgress)
        recorder.beginJournal(refused, clock.now())
        recorder.onUpdate(StateUpdate(network, StateValue.of("wifi"), clock.now()))

        val working =
            JournalWriter({ File(folder.root, "b") }, worker, StateCounter { }, FakeErrorHandler(), replay::onJournalProgress)
        recorder.switchJournal(working, clock.now())
        recorder.onUpdate(StateUpdate(network, StateValue.of("none"), clock.now()))

        val changes = logger.emitted.filter { it["event"] == StateAttributes.CHANGE_EVENT_NAME }
        assertEquals(listOf("none"), changes.map { it[StateAttributes.NEW_VALUE] })
        assertEquals(0, replay.waiting)
    }
}
