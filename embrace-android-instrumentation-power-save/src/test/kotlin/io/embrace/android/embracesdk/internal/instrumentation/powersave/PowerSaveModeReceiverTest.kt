package io.embrace.android.embracesdk.internal.instrumentation.powersave

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class PowerSaveModeReceiverTest {

    private val context = FlagRecordingContext()

    @Test
    fun `receiver is registered as not exported from API 33`() {
        register(versionAtLeast = true)
        assertEquals(Context.RECEIVER_NOT_EXPORTED, context.flags.single())
    }

    @Test
    fun `receiver is registered without flags below API 33`() {
        register(versionAtLeast = false)
        assertNull(context.flags.single())
    }

    @Test
    fun `power save mode is read on the background worker`() {
        val executor = BlockingScheduledExecutorService()
        val results = mutableListOf<Boolean>()
        var reads = 0
        val receiver = PowerSaveModeReceiver(
            FakeErrorHandler(),
            {
                PowerSaveModeSource {
                    reads++
                    true
                }
            },
            BackgroundWorker(executor),
            { results.add(it) },
        )
        val intent = object : Intent() {
            override fun getAction(): String = PowerManager.ACTION_POWER_SAVE_MODE_CHANGED
        }

        receiver.onReceive(context, intent)
        assertEquals(0, reads)
        assertTrue(results.isEmpty())

        executor.runCurrentlyBlocked()
        assertEquals(1, reads)
        assertEquals(listOf(true), results)
    }

    private fun register(versionAtLeast: Boolean) {
        PowerSaveModeReceiver(
            FakeErrorHandler(),
            { PowerSaveModeSource { false } },
            fakeBackgroundWorker(),
            {},
            { versionAtLeast },
        ).register(context)
    }
}
