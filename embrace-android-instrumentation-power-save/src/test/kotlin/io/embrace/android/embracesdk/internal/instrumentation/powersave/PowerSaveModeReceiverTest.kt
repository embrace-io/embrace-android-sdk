package io.embrace.android.embracesdk.internal.instrumentation.powersave

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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

    @Test
    fun `a power save change queued before unregister is not delivered`() {
        val executor = BlockingScheduledExecutorService()
        val results = mutableListOf<Boolean>()
        val receiver = PowerSaveModeReceiver(
            FakeErrorHandler(),
            { PowerSaveModeSource { true } },
            BackgroundWorker(executor),
            { results.add(it) },
        )
        val intent = object : Intent() {
            override fun getAction(): String = PowerManager.ACTION_POWER_SAVE_MODE_CHANGED
        }

        receiver.onReceive(context, intent)
        receiver.unregister(context)
        executor.runCurrentlyBlocked()
        assertTrue(results.isEmpty())
    }

    @Test
    fun `registration failure from API 33 is tracked`() {
        val failure = SecurityException("denied")
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        context.registerFailure = failure
        register(versionAtLeast = true, errorHandler = errorHandler)

        val error = errorHandler.sdkErrorMessages.single()
        assertEquals(SdkErrorType.RegistrationFail.toString(), error.msg)
        assertEquals(failure, error.throwable)
    }

    @Test
    fun `concurrent register and unregister leaves no registered receiver`() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(50) {
                val ctx = FlagRecordingContext()
                val receiver = createReceiver(versionAtLeast = false)
                val start = CountDownLatch(1)
                val tasks = listOf(
                    pool.submit { start.await().also { receiver.register(ctx) } },
                    pool.submit { start.await().also { receiver.unregister(ctx) } },
                )
                start.countDown()
                tasks.forEach { it.get(5, TimeUnit.SECONDS) }
                assertEquals(0, ctx.activeReceivers.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun register(versionAtLeast: Boolean, errorHandler: FakeErrorHandler = FakeErrorHandler()) {
        createReceiver(versionAtLeast, errorHandler).register(context)
    }

    private fun createReceiver(versionAtLeast: Boolean, errorHandler: FakeErrorHandler = FakeErrorHandler()) =
        PowerSaveModeReceiver(
            errorHandler,
            { PowerSaveModeSource { false } },
            fakeBackgroundWorker(),
            {},
            { versionAtLeast },
        )
}
