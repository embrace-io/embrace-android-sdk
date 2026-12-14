package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.session.UserSessionEvent
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Red-team cases for C5, user session event listeners. Belongs beside UserSessionEventDispatcherTest:
 * embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/session/orchestrator/
 *
 * Run: ./gradlew :embrace-android-core:testDebugUnitTest --tests "*UserSessionEventDispatcherRedTeamTest"
 *
 * The dispatcher does not exist in this shape at 9.5.0, where adding a listener replayed the active user session.
 */
internal class UserSessionEventDispatcherRedTeamTest {

    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var dispatcher: UserSessionEventDispatcher

    @Before
    fun setUp() {
        executor = BlockingScheduledExecutorService(blockingMode = true)
        dispatcher = UserSessionEventDispatcher(FakeErrorHandler(), BackgroundWorker(executor))
    }

    /**
     * C5 case 15. `Embrace.start(context)` returns once the held events are submitted to the worker, not once they
     * are delivered. A listener added straight after it, as 9.x code adds one, is documented to get "the user session
     * lifecycle events that occur from now on" (UserSessionApi.addUserSessionListener). The worker has not run yet,
     * as when it is still busy with the async instrumentation and connectivity registration queued during start.
     *
     * Expected to FAIL at c9e594e9d: the listener receives the event for the session that was already active.
     * `registering a listener delivers nothing by itself` in UserSessionEventDispatcherTest is the same sequence with
     * the worker run first, and gets the opposite outcome, so what an app sees depends on the worker's timing.
     */
    @Test
    fun `a listener added after start does not receive the event queued before it was added`() {
        val late = mutableListOf<String>()
        dispatcher.enqueue(UserSessionEvent.UserSessionActive.create("active-at-start"))
        dispatcher.startDelivering()

        dispatcher.addListener { late += it.userSessionId }
        executor.runCurrentlyBlocked()

        assertEquals(emptyList<String>(), late)
    }

    /**
     * C5 case 31. Expected to pass: an event queued while held and one queued after delivery started are both dropped
     * by a close that comes before the worker runs.
     */
    @Test
    fun `events submitted but not yet delivered are dropped by close`() {
        val events = mutableListOf<String>()
        dispatcher.addListener { events += it.userSessionId }
        dispatcher.enqueue(UserSessionEvent.UserSessionActive.create("a"))
        dispatcher.startDelivering()
        dispatcher.enqueue(UserSessionEvent.UserSessionEnded.create("a"))

        dispatcher.close()
        executor.runCurrentlyBlocked()

        assertEquals(emptyList<String>(), events)
    }
}
