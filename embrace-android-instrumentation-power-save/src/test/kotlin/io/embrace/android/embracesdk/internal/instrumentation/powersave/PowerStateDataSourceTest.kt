package io.embrace.android.embracesdk.internal.instrumentation.powersave

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.PowerState.PowerMode
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class PowerStateDataSourceTest {

    private lateinit var args: FakeInstrumentationArgs
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var dataSource: PowerStateDataSource

    @Before
    fun setUp() {
        args = FakeInstrumentationArgs(
            application = FakeApplication(),
            sessionPartIdSupplier = { "fake-session-part-id" },
        )
        executor = BlockingScheduledExecutorService()
        dataSource = PowerStateDataSource(
            args = args,
            backgroundWorker = BackgroundWorker(executor),
            powerSaveModeSourceProvider = { PowerSaveModeSource { true } },
        )
    }

    @Test
    fun `the initial read records the power state once capture is enabled`() {
        dataSource.onDataCaptureEnabled()
        executor.runCurrentlyBlocked()
        assertEquals(listOf(args.clock.now() to PowerMode.Low), args.destination.createdStateTokens.single().transitions)
    }

    @Test
    fun `an initial read queued before capture is disabled records no power state`() {
        dataSource.onDataCaptureEnabled()
        dataSource.onDataCaptureDisabled()
        executor.runCurrentlyBlocked()
        assertTrue(args.destination.createdStateTokens.isEmpty())
    }
}
