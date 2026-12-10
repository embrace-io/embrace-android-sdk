package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.session.UserSessionListener
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.session.UserSessionEvent
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

internal class UserSessionEventDispatcherTest {

    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var dispatcher: UserSessionEventDispatcher
    private val events = mutableListOf<String>()
    private val listener = UserSessionListener { events += it.userSessionId }

    @Before
    fun setUp() {
        executor = BlockingScheduledExecutorService(blockingMode = true)
        dispatcher = UserSessionEventDispatcher(FakeErrorHandler(), BackgroundWorker(executor))
        dispatcher.addListener(listener)
    }

    @Test
    fun `events are held until delivery starts, then delivered in order`() {
        dispatcher.enqueue(active("a"))
        dispatcher.enqueue(active("b"))
        executor.runCurrentlyBlocked()
        assertEquals(0, executor.submitCount)
        assertEquals(emptyList<String>(), events)

        dispatcher.startDelivering()
        dispatcher.enqueue(active("c"))
        executor.runCurrentlyBlocked()
        assertEquals(listOf("a", "b", "c"), events)
    }

    @Test
    fun `starting delivery twice delivers each event once`() {
        dispatcher.enqueue(active("a"))
        dispatcher.startDelivering()
        dispatcher.startDelivering()
        executor.runCurrentlyBlocked()
        assertEquals(listOf("a"), events)
    }

    @Test
    fun `events go to the listeners registered at delivery`() {
        val late = mutableListOf<String>()
        dispatcher.startDelivering()
        dispatcher.enqueue(active("a"))
        dispatcher.removeListener(listener)
        dispatcher.addListener { late += it.userSessionId }
        executor.runCurrentlyBlocked()
        assertEquals(emptyList<String>(), events)
        assertEquals(listOf("a"), late)
    }

    @Test
    fun `registering a listener delivers nothing by itself`() {
        val late = mutableListOf<String>()
        dispatcher.startDelivering()
        dispatcher.enqueue(active("a"))
        executor.runCurrentlyBlocked()
        dispatcher.addListener { late += it.userSessionId }
        executor.runCurrentlyBlocked()
        assertEquals(listOf("a"), events)
        assertEquals(emptyList<String>(), late)
    }

    @Test
    fun `registering the same listener twice delivers each event once`() {
        dispatcher.addListener(listener)
        dispatcher.startDelivering()
        dispatcher.enqueue(active("a"))
        executor.runCurrentlyBlocked()
        assertEquals(listOf("a"), events)
    }

    @Test
    fun `nothing is delivered once closed`() {
        dispatcher.enqueue(active("held"))
        dispatcher.startDelivering()
        dispatcher.enqueue(active("queued"))
        dispatcher.close()
        dispatcher.enqueue(active("late"))
        executor.runCurrentlyBlocked()
        assertEquals(emptyList<String>(), events)
    }

    private fun active(id: String) = UserSessionEvent.UserSessionActive.create(id)
}
