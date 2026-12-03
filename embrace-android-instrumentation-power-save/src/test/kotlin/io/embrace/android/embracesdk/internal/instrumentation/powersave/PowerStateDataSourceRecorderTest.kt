package io.embrace.android.embracesdk.internal.instrumentation.powersave

import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.createStateV2ConfigService
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Power saving as a state that is reported to the state recorder.
 */
internal class PowerStateDataSourceRecorderTest {

    private lateinit var args: FakeInstrumentationArgs
    private lateinit var declarations: MutableList<StateDeclaration>
    private lateinit var updates: MutableList<StateUpdate>

    @Before
    fun setUp() {
        args = FakeInstrumentationArgs(application = FakeApplication(), configService = createStateV2ConfigService())
        declarations = mutableListOf()
        updates = mutableListOf()
        args.eventBus.addHandler(StateDeclaration.KEY) { declarations += it }
        args.eventBus.addHandler(StateUpdate.KEY) { updates += it }
    }

    @Test
    fun `power state emits unknown immediately on capture start`() {
        PowerStateDataSource(args).onDataCaptureEnabled()

        val declaration = declarations.single()
        assertEquals("power", declaration.name)
        assertEquals(100, declaration.changeLimit)
        assertTrue(declaration.attributeKeys.isEmpty())
        assertNull(declaration.hostedReports)
        assertEquals("unknown", updates.first().value)
        assertTrue(updates.none { it.generated })
    }
}
