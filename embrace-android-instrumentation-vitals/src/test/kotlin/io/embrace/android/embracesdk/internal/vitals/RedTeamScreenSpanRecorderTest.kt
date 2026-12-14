package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeSpanToken
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource.Activity
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource.Navigation
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop.Reason.Hidden
import io.embrace.android.embracesdk.semconv.EmbScreenAttributes.EMB_SCREEN_ID
import io.embrace.android.embracesdk.semconv.EmbScreenAttributes.EMB_SCREEN_NAME
import io.embrace.android.embracesdk.semconv.EmbScreenAttributes.EMB_SCREEN_STOP_REASON
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Red-team cases for C10, the `emb-screen` span, on the real [ScreenDataSource] and recorder over the fake destination. Belongs
 * beside `ScreenSpanRecorderTest`.
 */
internal class RedTeamScreenSpanRecorderTest {

    private var partId: String? = "part"
    private lateinit var args: FakeInstrumentationArgs
    private lateinit var dataSource: ScreenDataSource

    private val spans: List<FakeSpanToken>
        get() = args.destination.createdSpans

    @Before
    fun setUp() {
        args = FakeInstrumentationArgs(sessionPartIdSupplier = { partId })
        dataSource = ScreenDataSource(args)
        dataSource.onDataCaptureEnabled()
    }

    /**
     * S4 and S25: the SDK is enabled after the visible Activity resumed, so its first pause is a stop with no start. The stop is
     * still recorded, with its id and reason.
     */
    @Test
    fun `a stop with no start before it is recorded with its id and reason`() {
        stop(Activity, 20, Hidden)
        val event = spans.single().events.single()
        assertEquals("screen_stop", event.name)
        assertEquals(mapOf(EMB_SCREEN_ID to "activity-1", EMB_SCREEN_STOP_REASON to "hidden"), event.attributes)
    }

    /**
     * S3: an Activity whose resume is seen twice with no pause between gives two starts with one id and then one stop.
     */
    @Test
    fun `two starts for one id with no stop between are both recorded`() {
        start("A", Activity, 10)
        start("A", Activity, 20)
        stop(Activity, 30, Hidden)
        assertEquals(listOf("screen_start", "screen_start", "screen_stop"), spans.single().events.map { it.name })
    }

    /**
     * S13: a session part ends on another thread (a manual end, or a session timer) while the main thread emits a screen start. The
     * recorder holds no span between `onPreSessionEnd` and `onPostSessionChange`. The provider's doc says the source "records every
     * screen start and stop on the `emb-screen` span".
     */
    @Test
    fun `a start emitted between a part ending and the next starting is recorded on one of the two spans`() {
        endPart()
        start("A", Activity, 10)
        startPart()

        val recorded = spans.flatMap { span -> span.events.map { it.attributes[EMB_SCREEN_NAME] } }
        assertEquals(listOf<Any?>("A"), recorded)
    }

    /**
     * S5: an Activity screen and a navigation screen of the same Activity stopping in the other order from how they started.
     */
    @Test
    fun `an Activity screen stopped before the navigation screen opened after it still pairs both by id`() {
        start("A", Activity, 10)
        start("Home", Navigation, 20)
        stop(Activity, 30, Hidden)
        stop(Navigation, 40, Hidden)
        assertEquals(
            listOf("activity-1", "navigation-1", "activity-1", "navigation-1"),
            spans.single().events.map { it.attributes[EMB_SCREEN_ID] },
        )
    }

    private fun start(name: String, source: ScreenSource, timeMs: Long) =
        args.eventBus.emit(ScreenStart.KEY, ScreenStart(name, source, ACTIVITY_ID, timeMs, screenTag = null))

    private fun stop(source: ScreenSource, timeMs: Long, reason: ScreenStop.Reason) =
        args.eventBus.emit(ScreenStop.KEY, ScreenStop(source, ACTIVITY_ID, timeMs, reason, screenTag = null))

    private fun endPart() = args.sessionEndListeners.forEach { it.onPreSessionEnd() }

    private fun startPart() = args.sessionChangeListeners.forEach { it.onPostSessionChange() }

    private companion object {
        const val ACTIVITY_ID = 1
    }
}
