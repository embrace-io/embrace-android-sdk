package io.embrace.android.embracesdk.internal.api.delegate

import android.app.Activity
import android.os.Build
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.lifecycle.ActivityLifecycle
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationSignal
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationSignal.ScreenChanged
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationSignal.ScreenSourceAttached
import io.embrace.android.embracesdk.internal.arch.navigation.getId
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop.Reason.Hidden
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop.Reason.Navigated
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

internal class ReportedScreenTrackerTest {

    /**
     * Screen events and navigation signals recorded into one list, so that their order is asserted.
     */
    private sealed interface Emitted {
        data class Start(
            val name: String,
            val screenId: Int,
            val timestampMs: Long,
            val navigationStartUptimeMs: Long?,
        ) : Emitted
        data class Stop(val screenId: Int, val timestampMs: Long, val reason: ScreenStop.Reason) : Emitted
        data class Signal(val signal: NavigationSignal) : Emitted
    }

    private lateinit var clock: FakeClock
    private lateinit var eventBus: EventBus
    private lateinit var emitted: MutableList<Emitted>
    private lateinit var tags: MutableList<Any?>
    private lateinit var mainThread: MutableList<Runnable>
    private lateinit var tracker: ReportedScreenTracker
    private lateinit var first: Activity
    private lateinit var second: Activity

    @Before
    fun setUp() {
        clock = FakeClock()
        eventBus = EventBus(FakeErrorHandler())
        emitted = mutableListOf()
        tags = mutableListOf()
        mainThread = mutableListOf()
        eventBus.addHandler(ScreenStart.KEY) {
            assertEquals(ScreenSource.Navigation, it.source)
            tags.add(it.screenTag)
            emitted.add(Emitted.Start(it.name, it.screenId, it.timestampMs, it.navigationStartUptimeMs))
        }
        eventBus.addHandler(ScreenStop.KEY) {
            assertEquals(ScreenSource.Navigation, it.source)
            tags.add(it.screenTag)
            emitted.add(Emitted.Stop(it.screenId, it.timestampMs, it.reason))
        }
        eventBus.addHandler(NavigationSignal.KEY) { emitted.add(Emitted.Signal(it)) }
        first = Activity()
        second = Activity()
        tracker = ReportedScreenTracker(
            clock = clock,
            eventBus = eventBus,
            errorHandler = FakeErrorHandler(),
            versionChecker = VersionChecker { Build.VERSION_CODES.Q >= it },
            uptimeMs = { UPTIME_MS },
            postToMainThread = { mainThread.add(it) },
        ).apply { subscribe() }
    }

    @Test
    fun `start emits a navigation screen in the resumed activity on the main thread with the navigation start in uptime`() {
        resume(first)
        val now = clock.tick(100)
        tracker.startScreen(HOME, navigationStartEpochMs = now - 40)
        assertEquals(emptyList<Emitted>(), emitted)

        runMainThread()
        val id = first.getId()
        assertEquals(
            listOf(
                Emitted.Signal(ScreenSourceAttached(id, now)),
                Emitted.Signal(ScreenChanged(id, HOME, now)),
                Emitted.Start(HOME, id, now, UPTIME_MS - 40),
            ),
            emitted,
        )
    }

    @Test
    fun `a null navigation start stays absent and a second start stops the first`() {
        resume(first)
        val homeStart = clock.tick(10)
        start(HOME, null)
        val detailsStart = clock.tick(10)
        start(DETAILS, detailsStart - 5)

        val id = first.getId()
        assertEquals(
            listOf(
                Emitted.Signal(ScreenSourceAttached(id, homeStart)),
                Emitted.Signal(ScreenChanged(id, HOME, homeStart)),
                Emitted.Start(HOME, id, homeStart, null),
                Emitted.Signal(ScreenChanged(id, DETAILS, detailsStart)),
                Emitted.Stop(id, detailsStart, Navigated),
                Emitted.Start(DETAILS, id, detailsStart, UPTIME_MS - 5),
            ),
            emitted,
        )
        // a stop carries its start's tag, and each screen has its own
        assertSame(tags[0], tags[1])
        assertNotSame(tags[1], tags[2])
    }

    @Test
    fun `stop and activity destroy emit a stop, and activity pause and resume emit neither event`() {
        resume(first)
        val id = first.getId()
        val homeStart = clock.tick(10)
        start(HOME, null)
        clock.tick(10)
        pause(first)
        clock.tick(10)
        resume(first)

        val stop = clock.tick(10)
        tracker.stopScreen()
        runMainThread()

        val detailsStart = clock.tick(10)
        start(DETAILS, null)
        val destroy = clock.tick(10)
        pause(first)
        eventBus.emit(ActivityLifecycle.DESTROYED, first)

        assertEquals(
            listOf(
                Emitted.Signal(ScreenSourceAttached(id, homeStart)),
                Emitted.Signal(ScreenChanged(id, HOME, homeStart)),
                Emitted.Start(HOME, id, homeStart, null),
                Emitted.Stop(id, stop, Navigated),
                Emitted.Signal(ScreenChanged(id, DETAILS, detailsStart)),
                Emitted.Start(DETAILS, id, detailsStart, null),
                Emitted.Stop(id, destroy, Hidden),
            ),
            emitted,
        )
    }

    @Test
    fun `a screen reported with no activity resumed starts when one next resumes, and one reported while paused changes in place`() {
        start(HOME, clock.now() - 20)
        assertEquals(emptyList<Emitted>(), emitted)

        val resume = clock.tick(10)
        resume(first)
        val id = first.getId()
        clock.tick(10)
        pause(first)
        val detailsStart = clock.tick(10)
        start(DETAILS, null)
        clock.tick(10)
        resume(second)

        assertEquals(
            listOf(
                Emitted.Signal(ScreenSourceAttached(id, resume)),
                Emitted.Signal(ScreenChanged(id, HOME, resume)),
                Emitted.Start(HOME, id, resume, UPTIME_MS - 20),
                Emitted.Signal(ScreenChanged(id, DETAILS, detailsStart)),
                Emitted.Stop(id, detailsStart, Navigated),
                Emitted.Start(DETAILS, id, detailsStart, null),
            ),
            emitted,
        )
    }

    private fun start(name: String, navigationStartEpochMs: Long?) {
        tracker.startScreen(name, navigationStartEpochMs)
        runMainThread()
    }

    private fun runMainThread() {
        val tasks = mainThread.toList()
        mainThread.clear()
        tasks.forEach(Runnable::run)
    }

    private fun resume(activity: Activity) {
        eventBus.emit(ActivityLifecycle.PRE_RESUMED, activity)
        eventBus.emit(ActivityLifecycle.RESUMED, activity)
        eventBus.emit(ActivityLifecycle.POST_RESUMED, activity)
    }

    private fun pause(activity: Activity) {
        eventBus.emit(ActivityLifecycle.PRE_PAUSED, activity)
        eventBus.emit(ActivityLifecycle.PAUSED, activity)
        eventBus.emit(ActivityLifecycle.POST_PAUSED, activity)
    }

    private companion object {
        const val HOME = "Home"
        const val DETAILS = "Details"
        const val UPTIME_MS = 5_000L
    }
}
