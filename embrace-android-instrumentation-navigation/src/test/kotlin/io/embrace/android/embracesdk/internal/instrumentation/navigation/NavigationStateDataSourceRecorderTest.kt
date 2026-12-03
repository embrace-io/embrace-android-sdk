package io.embrace.android.embracesdk.internal.instrumentation.navigation

import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.createStateV2ConfigService
import io.embrace.android.embracesdk.internal.arch.navigation.CurrentScreen
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.NavigationState.Screen
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The screen as a state that is reported to the state recorder.
 */
internal class NavigationStateDataSourceRecorderTest {

    private lateinit var args: FakeInstrumentationArgs
    private lateinit var declarations: MutableList<StateDeclaration>
    private lateinit var updates: MutableList<StateUpdate>
    private lateinit var dataSource: NavigationStateDataSource

    @Before
    fun setUp() {
        args = FakeInstrumentationArgs(configService = createStateV2ConfigService())
        declarations = mutableListOf()
        updates = mutableListOf()
        args.eventBus.addHandler(StateDeclaration.KEY) { declarations += it }
        args.eventBus.addHandler(StateUpdate.KEY) { updates += it }
        dataSource = NavigationStateDataSource(args).apply { onDataCaptureEnabled() }
    }

    @Test
    fun `the screen is declared with the one limit above the rest, its two keys, and as a state a hosted SDK may report`() {
        val declaration = declarations.single()
        assertEquals("screen-automatic", declaration.name)
        assertEquals(1_000, declaration.changeLimit)
        assertEquals(listOf("smoothness.dropped_frames", "smoothness.expected_frames"), declaration.attributeKeys)
        assertTrue(declaration.hostedReports != null)
    }

    @Test
    fun `the screen starts as a placeholder that is marked as made up, and a screen the app shows is not`() {
        args.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(Screen.Named("home"), args.clock.tick()))
        args.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(Screen.Backgrounded, args.clock.tick()))

        assertEquals(listOf("Initializing", "home", "Backgrounded"), updates.map { it.value })
        assertEquals(listOf(true, false, true), updates.map { it.generated })
    }

    @Test
    fun `a hosted SDK's screen is the app's own, even under a name the SDK also makes up`() {
        checkNotNull(declarations.single().hostedReports).onHostedReport("Backgrounded", args.clock.tick())

        assertEquals("Backgrounded", updates.last().value)
        assertFalse(updates.last().generated)
        assertEquals(Screen.Named("Backgrounded"), dataSource.getCurrentStateValue())
    }

    @Test
    fun `change away from a hosted screen takes its attributes from the native attribute sources`() {
        args.navigationTrackingService.addScreenAttributesSource { setAttribute -> setAttribute("smoothness.dropped_frames", "3") }
        checkNotNull(declarations.single().hostedReports).onHostedReport("hosted-home", args.clock.tick())
        args.eventBus.emitState(CurrentScreen.KEY, CurrentScreen(Screen.Named("native-cart"), args.clock.tick()))

        assertEquals(listOf("Initializing", "hosted-home", "native-cart"), updates.map { it.value })
        // the placeholder the hosted screen replaced was no app screen, so nothing describes it
        assertTrue(updates[1].attributes.isEmpty())
        assertEquals(mapOf("smoothness.dropped_frames" to "3"), updates.last().attributes)
    }

    @Test
    fun `nothing is started for the screen where a session part would have started a span`() {
        assertTrue(args.destination.createdStateTokens.isEmpty())
        assertTrue(dataSource.currentStateAttributes().isEmpty())
    }
}
