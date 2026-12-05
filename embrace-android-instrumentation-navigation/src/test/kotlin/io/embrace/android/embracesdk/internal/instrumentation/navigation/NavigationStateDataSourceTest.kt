package io.embrace.android.embracesdk.internal.instrumentation.navigation

import android.app.Activity
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.createOtelBehavior
import io.embrace.android.embracesdk.internal.arch.navigation.CurrentScreen
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationSignal
import io.embrace.android.embracesdk.internal.arch.navigation.ScreenAttributesSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.NavigationState.Screen
import io.embrace.android.embracesdk.internal.config.remote.OtelKotlinSdkConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.resolved.AppStateConfig
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.state.model.StateUpdate
import io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class NavigationStateDataSourceTest {
    private lateinit var dataSource: NavigationStateDataSource
    private lateinit var args: FakeInstrumentationArgs

    @Before
    fun setUp() {
        args = FakeInstrumentationArgs(
            sessionPartIdSupplier = { "session-part-id" },
        )
        dataSource = NavigationStateDataSource(args).apply { onDataCaptureEnabled() }
    }

    @Test
    fun `state updated when the current screen changes`() {
        assertEquals(Screen.Initializing, dataSource.getCurrentStateValue())
        args.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(Screen.Named("home"), args.clock.tick()))
        assertEquals(Screen.Named("home"), dataSource.getCurrentStateValue())
        args.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(Screen.Named("settings"), args.clock.tick()))
        assertEquals(Screen.Named("settings"), dataSource.getCurrentStateValue())
    }

    @Test
    fun `app screen with the name of system screen value is a distinct state value`() {
        // Make sure two screens with the same string representations are treated as distinct because one is a system state value
        val dupeNamedScreen = Screen.Named("Backgrounded")
        assertEquals(Screen.Backgrounded.toString(), dupeNamedScreen.toString())

        val token = args.destination.createdStateTokens.single()
        val appScreenTime = args.clock.tick()
        args.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(dupeNamedScreen, appScreenTime))
        assertNotEquals(Screen.Backgrounded, dataSource.getCurrentStateValue())

        val backgroundTime = args.clock.tick()
        args.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(Screen.Backgrounded, backgroundTime))
        assertEquals(Screen.Backgrounded, dataSource.getCurrentStateValue())

        val foregroundTime = args.clock.tick()
        args.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(dupeNamedScreen, foregroundTime))
        assertNotEquals(Screen.Backgrounded, dataSource.getCurrentStateValue())

        assertEquals(
            listOf(
                Pair(appScreenTime, dupeNamedScreen),
                Pair(backgroundTime, Screen.Backgrounded),
                Pair(foregroundTime, dupeNamedScreen),
            ),
            token.transitions,
        )
    }

    @Test
    fun `a data source enabled after a screen change is replayed the current screen`() {
        args.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(Screen.Named("home"), args.clock.tick()))

        val lateDataSource = NavigationStateDataSource(args).apply { onDataCaptureEnabled() }

        assertEquals(Screen.Named("home"), lateDataSource.getCurrentStateValue())
    }

    @Test
    fun `screen attributes for the screen being left are recorded on the transition away from it`() {
        val source = CountingScreenAttributesSource()
        args.navigationTrackingService.addScreenAttributesSource(source)
        val token = args.destination.createdStateTokens.single()

        showScreen(Screen.Named("home"))
        showScreen(Screen.Named("settings"))
        showScreen(Screen.Named("profile"))

        // leaving the Initializing system state records nothing
        assertEquals(
            listOf(emptyMap(), mapOf("screen.visit" to "2"), mapOf("screen.visit" to "3")),
            token.transitionAttributes,
        )
    }

    @OptIn(ExperimentalSemconv::class)
    @Test
    fun `with state journaled a screen update declares the two frame count keys and carries the outgoing screen's counts`() {
        val journaledArgs = FakeInstrumentationArgs(
            configService = FakeConfigService(
                config = EmbraceConfig(
                    appState = { AppStateConfig(journalRolloutEnabled = { true }) },
                    autoDataCapture = { AutoDataCaptureConfig(stateCaptureEnabled = { true }) },
                    persistence = { PersistenceConfig(multiFileEnabled = { true }) },
                ),
                otelBehavior = createOtelBehavior(
                    remoteCfg = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 100.0f)),
                ),
            ),
            sessionPartIdSupplier = { "session-part-id" },
        )
        val updates = mutableListOf<StateUpdate>()
        journaledArgs.eventBus.addHandler(StateUpdate.KEY) { updates.add(it) }
        journaledArgs.navigationTrackingService.addScreenAttributesSource { sink ->
            sink(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES, "3")
            sink(EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES, "60")
        }
        NavigationStateDataSource(journaledArgs).onDataCaptureEnabled()

        journaledArgs.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(Screen.Named("home"), journaledArgs.clock.tick()))
        journaledArgs.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(Screen.Named("settings"), journaledArgs.clock.tick()))

        val leavingHome = updates.last()
        assertEquals("settings", leavingHome.value.text)
        assertEquals(
            listOf(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES, EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES),
            leavingHome.declaration.attributeKeys,
        )
        assertEquals("3", leavingHome.attributes[EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES])
        assertEquals("60", leavingHome.attributes[EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES])
    }

    @Test
    fun `screen attributes from every source are merged`() {
        args.navigationTrackingService.addScreenAttributesSource { sink -> sink("a", "1") }
        args.navigationTrackingService.addScreenAttributesSource { sink -> sink("b", "2") }
        val token = args.destination.createdStateTokens.single()

        showScreen(Screen.Named("home"))
        showScreen(Screen.Named("settings"))

        assertEquals(mapOf("a" to "1", "b" to "2"), token.transitionAttributes.last())
    }

    @Test
    fun `leaving a system state records nothing but still collects, so its frames are not attributed to the next screen`() {
        val source = CountingScreenAttributesSource()
        args.navigationTrackingService.addScreenAttributesSource(source)
        val token = args.destination.createdStateTokens.single()

        showScreen(Screen.Named("home"))
        showScreen(Screen.Backgrounded)
        showScreen(Screen.Named("home"))

        assertEquals(
            listOf(emptyMap(), mapOf("screen.visit" to "2"), emptyMap()),
            token.transitionAttributes,
        )
        assertEquals(3, source.collectCount)
    }

    @Test
    fun `screen attributes are only collected when the screen actually changes`() {
        val source = CountingScreenAttributesSource()
        args.navigationTrackingService.addScreenAttributesSource(source)

        showScreen(Screen.Named("home"))
        showScreen(Screen.Named("home"))

        assertEquals(1, source.collectCount)
    }

    @Test
    fun `ending the state span does not collect screen attributes, so they carry over to the screen's departure`() {
        val source = CountingScreenAttributesSource()
        args.navigationTrackingService.addScreenAttributesSource(source)

        showScreen(Screen.Named("home"))
        dataSource.onPreSessionEnd()
        dataSource.onPostSessionChange()
        assertEquals(1, source.collectCount)

        showScreen(Screen.Named("settings"))
        val nextPartToken = args.destination.createdStateTokens.last()
        assertEquals(listOf(mapOf("screen.visit" to "2")), nextPartToken.transitionAttributes)
    }

    @Test
    fun `no screen attributes are recorded without a source`() {
        val token = args.destination.createdStateTokens.single()

        showScreen(Screen.Named("home"))
        dataSource.onPreSessionEnd()

        assertEquals(listOf(emptyMap<String, String>()), token.transitionAttributes)
    }

    private fun showScreen(screen: Screen) {
        args.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(screen, args.clock.tick()))
    }

    @Test
    fun `transitions capped at limit`() {
        dataSource.onDataCaptureEnabled()
        val token = args.destination.createdStateTokens.single()

        repeat(1001) { i ->
            showScreen(Screen.Named(if (i % 2 == 0) "about" else "contacts"))
        }

        assertEquals(1000, token.transitions.size)
    }

    @Test
    fun `activity events resolve the current screen until data capture is disabled`() {
        val source = NavigationStateInstrumentationProvider().factoryProvider(args)().apply { onDataCaptureEnabled() }
        val resumed = DopeActivity()
        args.eventBus.startActivity(resumed)
        args.eventBus.resumeActivity(resumed)
        assertEquals(Screen.Named("DopeActivity"), args.eventBus.currentState(CurrentScreen.KEY)?.screen)

        val signals = mutableListOf<NavigationSignal>()
        args.eventBus.addHandler(NavigationSignal.KEY) { signals.add(it) }
        source.onDataCaptureDisabled()
        val activity = Activity()
        args.eventBus.startActivity(activity)
        args.eventBus.resumeActivity(activity)
        assertTrue(signals.isEmpty())
    }

    private class CountingScreenAttributesSource : ScreenAttributesSource {
        var collectCount = 0

        override fun writeAttributes(setAttribute: (key: String, value: String) -> Unit) {
            collectCount++
            setAttribute("screen.visit", collectCount.toString())
        }
    }
}
