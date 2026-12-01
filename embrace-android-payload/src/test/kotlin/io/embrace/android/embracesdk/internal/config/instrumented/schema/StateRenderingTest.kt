package io.embrace.android.embracesdk.internal.config.instrumented.schema

import io.embrace.android.embracesdk.internal.config.instrumented.InstrumentedConfigImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class StateRenderingTest {

    @Test
    fun `there is no rendering by default`() {
        assertNull(InstrumentedConfigImpl.enabledFeatures.getStateRendering())
    }

    @Test
    fun `a name this SDK does not know gives the default`() {
        val config = object : EnabledFeatureConfig {
            override fun getStateRenderingName(): String = "FUTURE"
        }
        assertNull(config.getStateRendering())
        val verbose = object : EnabledFeatureConfig {
            override fun getStateRenderingName(): String = "VERBOSE"
        }
        assertEquals(StateRendering.VERBOSE, verbose.getStateRendering())
    }

    @Test
    fun `constant names are stable`() {
        // the Gradle plugin selects a constant by name
        assertEquals(listOf("ASSOCIATION", "VERBOSE"), StateRendering.entries.map { it.name })
    }
}
