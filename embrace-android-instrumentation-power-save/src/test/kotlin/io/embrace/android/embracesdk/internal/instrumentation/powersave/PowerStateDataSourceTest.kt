package io.embrace.android.embracesdk.internal.instrumentation.powersave

import android.content.Context
import android.os.PowerManager
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDeclaration
import io.embrace.android.embracesdk.internal.arch.datasource.StateUpdate
import io.embrace.android.embracesdk.internal.config.resolved.AppStateConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class PowerStateDataSourceTest {

    private val declarations = mutableListOf<StateDeclaration>()
    private val updates = mutableListOf<StateUpdate>()

    @Test
    fun `journaled power state is declared with its limit and no keys and starts as unknown`() {
        val args = args(journaled = true, powerManager = null)

        PowerStateDataSource(args).onDataCaptureEnabled()

        val declaration = declarations.single()
        assertEquals("power", declaration.name)
        assertEquals(100, declaration.maxChangesInPart)
        assertTrue(declaration.attributeKeys.isEmpty())
        assertEquals(StateValue("unknown", generated = false), updates.single().value)
    }

    @Test
    fun `power state without journaling reports nothing until low is seen`() {
        val args = args(journaled = false, powerManager = null)

        val dataSource = PowerStateDataSource(args)
        dataSource.onDataCaptureEnabled()

        assertTrue(declarations.isEmpty())
        assertTrue(updates.isEmpty())
        assertTrue(args.destination.createdStateTokens.isEmpty())
        assertEquals("unknown", dataSource.getCurrentStateValue().toString())
    }

    private fun args(journaled: Boolean, powerManager: PowerManager?): FakeInstrumentationArgs {
        val config = if (journaled) {
            EmbraceConfig(
                appState = { AppStateConfig(enabled = { true }) },
                persistence = { PersistenceConfig(multiFileEnabled = { true }) },
            )
        } else {
            EmbraceConfig()
        }
        return FakeInstrumentationArgs(
            application = FakeApplication(),
            configService = FakeConfigService(config = config),
            sessionPartIdSupplier = { "part-id" },
            systemServiceSupplier = { name -> powerManager.takeIf { name == Context.POWER_SERVICE } },
        ).also {
            it.eventBus.addHandler(StateDeclaration.KEY) { declaration -> declarations.add(declaration) }
            it.eventBus.addHandler(StateUpdate.KEY) { update -> updates.add(update) }
        }
    }
}
