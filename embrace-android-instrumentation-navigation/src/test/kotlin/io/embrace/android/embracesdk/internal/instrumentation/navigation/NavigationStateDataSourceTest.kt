package io.embrace.android.embracesdk.internal.instrumentation.navigation

import android.app.Activity
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDeclaration
import io.embrace.android.embracesdk.internal.arch.datasource.StateUpdate
import io.embrace.android.embracesdk.internal.arch.navigation.CurrentScreen
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationSignal
import io.embrace.android.embracesdk.internal.arch.navigation.ScreenAttributesSource
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.NavigationState.Screen
import io.embrace.android.embracesdk.internal.config.resolved.AppStateConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class NavigationStateDataSourceTest {
    private lateinit var dataSource: NavigationStateDataSource
    private lateinit var args: FakeInstrumentationArgs
    private lateinit var journaledArgs: FakeInstrumentationArgs
    private val declarations = mutableListOf<StateDeclaration>()
    private val updates = mutableListOf<StateUpdate>()

    @Before
    fun setUp() {
        args = FakeInstrumentationArgs(
            sessionPartIdSupplier = { "session-part-id" },
        )
        dataSource = NavigationStateDataSource(args).apply { onDataCaptureEnabled() }
        journaledArgs = FakeInstrumentationArgs(
            configService = FakeConfigService(
                config = EmbraceConfig(
                    appState = { AppStateConfig(enabled = { true }) },
                    persistence = { PersistenceConfig(multiFileEnabled = { true }) },
                ),
            ),
        )
        journaledArgs.eventBus.addHandler(StateDeclaration.KEY) { declarations.add(it) }
        journaledArgs.eventBus.addHandler(StateUpdate.KEY) { updates.add(it) }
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

    private fun showJournaledScreen(screen: Screen) {
        journaledArgs.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(screen, journaledArgs.clock.tick()))
    }

    @Test
    fun `journaled screen state is declared with its limit and the keys of the screen being left`() {
        NavigationStateDataSource(journaledArgs).onDataCaptureEnabled()

        val declaration = declarations.single()
        assertEquals("screen-automatic", declaration.name)
        assertEquals(1000, declaration.maxChangesInPart)
        assertEquals(listOf("smoothness.dropped_frames", "smoothness.expected_frames"), declaration.attributeKeys)
    }

    @Test
    fun `journaled screen state starts as a generated initializing value`() {
        NavigationStateDataSource(journaledArgs).onDataCaptureEnabled()

        val first = updates.single()
        assertEquals(StateValue("Initializing", generated = true), first.value)
        assertTrue(first.value.generated)
        assertTrue(journaledArgs.destination.createdStateTokens.isEmpty())
    }

    @Test
    fun `journaled change away from an app screen carries that screen's frame counts under the declared keys`() {
        journaledArgs.navigationTrackingService.addScreenAttributesSource { sink ->
            sink("smoothness.dropped_frames", "4")
            sink("smoothness.expected_frames", "120")
        }
        NavigationStateDataSource(journaledArgs).onDataCaptureEnabled()

        showJournaledScreen(Screen.Named("home"))
        showJournaledScreen(Screen.Named("settings"))

        assertEquals(
            mapOf("smoothness.dropped_frames" to "4", "smoothness.expected_frames" to "120"),
            updates.last().attributes,
        )
    }

    /**
     * Pins a known shortfall: screen names are not validated against a set of templates, so a name containing an id
     * is recorded as a distinct value. This test fails once such names are rejected or normalized to a template.
     */
    @Test
    fun `journaled screen state takes a screen name that holds an id as it is given`() {
        NavigationStateDataSource(journaledArgs).onDataCaptureEnabled()

        showJournaledScreen(Screen.Named("order/8f14e45f-ceea-467f-a0e6-5c1b2f1d3a77"))

        assertEquals("order/8f14e45f-ceea-467f-a0e6-5c1b2f1d3a77", updates.last().value.text)
    }

    @Test
    fun `journaled change away from an app screen carries the screen attributes and one away from a generated value carries none`() {
        val source = CountingScreenAttributesSource()
        journaledArgs.navigationTrackingService.addScreenAttributesSource(source)
        NavigationStateDataSource(journaledArgs).onDataCaptureEnabled()

        showJournaledScreen(Screen.Named("home"))
        showJournaledScreen(Screen.Named("settings"))
        showJournaledScreen(Screen.Backgrounded)
        showJournaledScreen(Screen.Named("home"))

        assertEquals(
            listOf("Initializing", "home", "settings", "Backgrounded", "home"),
            updates.map { it.value.text },
        )
        assertEquals(
            listOf(emptyMap(), emptyMap(), mapOf("screen.visit" to "2"), mapOf("screen.visit" to "3"), emptyMap()),
            updates.map { it.attributes },
        )
        assertEquals(listOf(true, false, false, true, false), updates.map { it.value.generated })
        // leaving the two generated values collects too, to discard what had accrued
        assertEquals(4, source.collectCount)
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
