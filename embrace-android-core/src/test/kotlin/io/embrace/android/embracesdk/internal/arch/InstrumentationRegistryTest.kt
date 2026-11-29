package io.embrace.android.embracesdk.internal.arch

import android.app.Application
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeDataSource
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInstrumentationProvider
import io.embrace.android.embracesdk.fakes.LazyInitStateDataSource
import io.embrace.android.embracesdk.fakes.TestInstrumentationProvider
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.internal.arch.datasource.DataSource
import io.embrace.android.embracesdk.internal.arch.datasource.StateUpdate
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.config.resolved.AppStateConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.semconv.EmbStateTransitionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class InstrumentationRegistryTest {

    private lateinit var registry: InstrumentationRegistry
    private lateinit var dataSource: FakeDataSource
    private lateinit var configService: FakeConfigService
    private lateinit var executorService: BlockingScheduledExecutorService

    @Before
    fun setUp() {
        dataSource = FakeDataSource(Application())
        configService = FakeConfigService()
        executorService = BlockingScheduledExecutorService(blockingMode = false)
        registry = InstrumentationRegistryImpl(
            FakeErrorHandler(throwOnSdkError = false),
        )
    }

    @Test
    fun `test instrumentation provider load`() {
        val args = FakeInstrumentationArgs(Application())
        val initOrder = mutableListOf<Int>()
        val providers = listOf<InstrumentationProvider>(
            FakeInstrumentationProvider(1000, initOrder::add),
            FakeInstrumentationProvider(10, initOrder::add),
            FakeInstrumentationProvider(100, initOrder::add),
        )
        registry.loadInstrumentations(providers, args)
        assertEquals(listOf(10, 100, 1000), initOrder)
    }

    @Test
    fun `a provider that throws before registering does not stop the providers after it`() {
        val args = FakeInstrumentationArgs(Application())
        val initOrder = mutableListOf<Int>()
        val broken = object : InstrumentationProvider {
            override val priority: Int = 10
            override val asyncInit: Boolean
                get() = throw NoClassDefFoundError("boom")

            override fun register(args: InstrumentationArgs) = null
        }
        registry.loadInstrumentations(listOf(broken, FakeInstrumentationProvider(100, initOrder::add)), args)
        assertEquals(listOf(100), initOrder)
    }

    @Test
    fun `add creates and enables the data source`() {
        assertEquals(dataSource, registry.add { dataSource })
        assertEquals(dataSource, registry.findByType(FakeDataSource::class))
        assertEquals(1, dataSource.enableDataCaptureCount)
    }

    @Test
    fun `add ignores a factory that returns null`() {
        assertNull(registry.add<FakeDataSource> { null })
        assertNull(registry.findByType(FakeDataSource::class))
    }

    @Test
    fun `close disables registered data sources`() {
        registry.add { dataSource }
        registry.close()
        assertEquals(1, dataSource.disableDataCaptureCount)
    }

    @Test
    fun `data source added after close is not created or registered`() {
        registry.close()
        var invoked = false
        assertNull(
            registry.add {
                invoked = true
                dataSource
            },
        )
        assertFalse(invoked)
        assertNull(registry.findByType(FakeDataSource::class))
        assertEquals(0, dataSource.enableDataCaptureCount)
        assertEquals(0, dataSource.disableDataCaptureCount)
    }

    @Test
    fun `a data source is built without holding the registry's lock`() {
        val lock = Any()
        registry = InstrumentationRegistryImpl(FakeErrorHandler(), lock)
        var lockHeldWhileBuilding = true
        registry.add {
            lockHeldWhileBuilding = Thread.holdsLock(lock)
            dataSource
        }
        assertFalse(lockHeldWhileBuilding)
        assertEquals(1, dataSource.enableDataCaptureCount)
    }

    @Test
    fun `a data source built while the registry closes is disabled without being enabled`() {
        assertNull(
            registry.add {
                registry.close()
                dataSource
            },
        )
        assertNull(registry.findByType(FakeDataSource::class))
        assertEquals(0, dataSource.enableDataCaptureCount)
        assertEquals(1, dataSource.disableDataCaptureCount)
    }

    @Test
    fun `verify session lifecycle listeners`() {
        val provider =
            FakeInstrumentationProvider(
                priority = 1000,
                action = {},
                dataSourceFactory = { dataSource },
            )

        assertEquals(0, dataSource.sessionEnds)
        assertEquals(0, dataSource.sessionChanges)

        registry.loadInstrumentations(
            instrumentationProviders = listOf(provider),
            args = FakeInstrumentationArgs(Application()),
        )
        registry.onPreSessionEnd()
        registry.onPostSessionChange()
        assertEquals(1, dataSource.sessionEnds)
        assertEquals(1, dataSource.sessionChanges)
    }

    @Test
    fun `a data source that throws in a session hook does not stop the sources after it`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        registry = InstrumentationRegistryImpl(errorHandler)
        registry.add { ThrowingDataSource() }
        registry.add { dataSource }

        registry.onPreSessionEnd()
        registry.onPostSessionChange()

        assertEquals(1, dataSource.sessionEnds)
        assertEquals(1, dataSource.resetCount)
        assertEquals(1, dataSource.sessionChanges)
        assertEquals(3, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `async provider registers and enables capture on a worker, not the calling thread`() {
        val executor = BlockingScheduledExecutorService(blockingMode = true)
        val args = FakeInstrumentationArgs(
            application = Application(),
            backgroundWorkerSupplier = { BackgroundWorker(executor) },
        )
        var registerCount = 0
        val provider = FakeInstrumentationProvider(
            action = { registerCount++ },
            dataSourceFactory = { dataSource },
            asyncInit = true,
        )

        registry.loadInstrumentations(listOf(provider), args)

        // nothing ran on the calling thread - it was all deferred to the worker
        assertEquals(0, registerCount)
        assertNull(registry.findByType(FakeDataSource::class))
        assertEquals(0, dataSource.enableDataCaptureCount)

        // register and the enable callback both happen in a single worker task
        executor.runCurrentlyBlocked()
        assertEquals(1, registerCount)
        assertEquals(dataSource, registry.findByType(FakeDataSource::class))
        assertEquals(1, dataSource.enableDataCaptureCount)
    }

    @Test
    fun `sync provider enables capture on the calling thread`() {
        val args = FakeInstrumentationArgs(Application())
        val provider = FakeInstrumentationProvider(
            action = {},
            dataSourceFactory = { dataSource },
        )

        registry.loadInstrumentations(listOf(provider), args)
        assertEquals(dataSource, registry.findByType(FakeDataSource::class))
        assertEquals(1, dataSource.enableDataCaptureCount)
    }

    @Test
    fun `current states include a value type only for active states whose current value is a system value`() {
        val args = FakeInstrumentationArgs(Application())
        registry.loadInstrumentations(listOf(TestInstrumentationProvider()), args)
        val dataSource = checkNotNull(registry.findByType(TestStateDataSource::class))
        assertEquals(mapOf(dataSource.stateAttributeKey to "UNKNOWN"), registry.getCurrentStates())

        dataSource.onStateChange(TestStateValue.SystemValue("foo"), args.clock.tick())
        assertEquals(
            mapOf(
                dataSource.stateAttributeKey to TestStateValue.SystemValue("foo"),
                dataSource.stateValueTypeAttributeKey to EmbStateTransitionAttributes.EmbStateValueTypeValues.SYSTEM,
            ),
            registry.getCurrentStates(),
        )

        dataSource.onStateChange(TestStateValue.NonSystemValue("foo"), args.clock.tick())
        assertEquals(
            mapOf(dataSource.stateAttributeKey to TestStateValue.NonSystemValue("foo")),
            registry.getCurrentStates(),
        )
    }

    @Test
    fun `datasource iteration is threadsafe`() {
        val iterationStarted = CountDownLatch(1)
        val continueIteration = CountDownLatch(1)
        val newDataSource = FakeDataSource(Application())

        registry.add {
            BlockingTestDataSource(iterationStarted, continueIteration)
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val iterationDone = executor.submit {
                registry.onPostSessionChange()
            }
            assertTrue(iterationStarted.await(1, TimeUnit.SECONDS))
            registry.add { newDataSource }
            continueIteration.countDown()
            iterationDone.get(1, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }

        assertEquals("Datasource added during registry iteration should not be touched", 0, newDataSource.sessionChanges)
        registry.onPostSessionChange()
        assertEquals(1, newDataSource.sessionChanges)
    }

    @Test
    fun `getCurrentStates includes only active state sources`() {
        val args = FakeInstrumentationArgs(Application())
        val activeStateSource = TestStateDataSource(args)
        val inactiveStateSource = LazyInitStateDataSource(args)
        registry.add { activeStateSource }
        registry.add { inactiveStateSource }
        registry.add { dataSource }
        activeStateSource.onStateChange("active_value", 1000L)

        // non-state sources and state sources that haven't started capturing are excluded
        assertEquals(
            mapOf(activeStateSource.stateAttributeKey to "active_value"),
            registry.getCurrentStates(),
        )

        // a lazily-initialized state source is included once its first state change activates it
        inactiveStateSource.onStateChange("lazy_value", 2000L)
        assertEquals(
            mapOf(
                activeStateSource.stateAttributeKey to "active_value",
                inactiveStateSource.stateAttributeKey to "lazy_value",
            ),
            registry.getCurrentStates(),
        )
    }

    private class ThrowingDataSource : DataSource, SessionPartEndListener, SessionPartChangeListener {
        override val instrumentationName: String = "throwing_data_source"

        override fun onDataCaptureEnabled() {}
        override fun onDataCaptureDisabled() {}
        override fun resetDataCaptureLimits() = error("reset")
        override fun <T> captureTelemetry(
            inputValidation: () -> Boolean,
            invalidInputCallback: () -> Unit,
            action: TelemetryDestination.() -> T?,
        ): T? = null

        override fun onPreSessionEnd() = error("end")
        override fun onPostSessionChange() = error("change")
    }

    private class BlockingTestDataSource(
        private val iterationStarted: CountDownLatch,
        private val mayContinue: CountDownLatch,
    ) : DataSource, SessionPartChangeListener {
        override val instrumentationName: String = "blocking_test_data_source"

        override fun onDataCaptureEnabled() {}
        override fun onDataCaptureDisabled() {}
        override fun resetDataCaptureLimits() {}
        override fun <T> captureTelemetry(
            inputValidation: () -> Boolean,
            invalidInputCallback: () -> Unit,
            action: TelemetryDestination.() -> T?,
        ): T? = null

        override fun onPostSessionChange() {
            iterationStarted.countDown()
            mayContinue.await(1, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `a hosted state report reaches the data source whose state has that name`() {
        val args = journaledArgs()
        val updates = mutableListOf<StateUpdate>()
        args.eventBus.addHandler(StateUpdate.KEY) { updates.add(it) }
        registry.add { TestStateDataSource(args) }
        val timeMs = args.clock.now()

        assertTrue(registry.reportHostedState("test", "hosted-value", timeMs))

        val update = updates.last()
        assertEquals("test", update.name)
        assertEquals(StateValue("hosted-value"), update.value)
        assertEquals(timeMs, update.timeMs)
    }

    @Test
    fun `a hosted state report for a name no state data source has is refused`() {
        val args = journaledArgs()
        val updates = mutableListOf<StateUpdate>()
        args.eventBus.addHandler(StateUpdate.KEY) { updates.add(it) }
        assertFalse(registry.reportHostedState("test", "hosted-value", args.clock.now()))

        registry.add { TestStateDataSource(args) }
        val updatesBefore = updates.size

        assertFalse(registry.reportHostedState("unknown-state", "hosted-value", args.clock.now()))
        assertEquals(updatesBefore, updates.size)
    }

    private fun journaledArgs() = FakeInstrumentationArgs(
        configService = FakeConfigService(
            config = EmbraceConfig(
                appState = { AppStateConfig(enabled = { true }) },
                persistence = { PersistenceConfig(multiFileEnabled = { true }) },
            ),
        ),
    )
}
