package io.embrace.android.embracesdk.internal.instrumentation.powersave

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class RedTeamPowerSaveReceiverTest {

    // C14 Case 25: not-exported API 33 overload throwing is tracked as RegistrationFail
    @Test
    fun `API 33 registerReceiver throwing is tracked as RegistrationFail`() {
        val failure = SecurityException("denied")
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val throwingContext = object : ContextWrapper(null) {
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? {
                throw failure
            }
        }
        PowerSaveModeReceiver(
            errorHandler = errorHandler,
            powerSaveModeSourceProvider = { PowerSaveModeSource { false } },
            backgroundWorker = fakeBackgroundWorker(),
            callback = {},
            versionChecker = { true },
        ).register(throwingContext)

        assertEquals(SdkErrorType.RegistrationFail.toString(), errorHandler.sdkErrorMessages.single().msg)
        assertEquals(failure, errorHandler.sdkErrorMessages.single().throwable)
    }

    // FINDING (C14 Case 26): calling register twice registers the receiver twice
    @Test
    fun `finding - calling register twice must not register the receiver twice`() {
        val ctx = FlagRecordingContext()
        val receiver = PowerSaveModeReceiver(
            errorHandler = FakeErrorHandler(throwOnSdkError = false),
            powerSaveModeSourceProvider = { PowerSaveModeSource { false } },
            backgroundWorker = fakeBackgroundWorker(),
            callback = {},
            versionChecker = { true },
        )
        receiver.register(ctx)
        receiver.register(ctx)

        assertEquals("Receiver should only be registered once", 1, ctx.flags.size)
    }

    // FINDING (regression from #5230): queued onReceive callback runs after unregister (onDataCaptureDisabled)
    @Test
    fun `finding - queued onReceive task must not invoke callback after unregister`() {
        val executor = BlockingScheduledExecutorService(blockingMode = true)
        val callbacks = mutableListOf<Boolean>()
        val receiver = PowerSaveModeReceiver(
            errorHandler = FakeErrorHandler(throwOnSdkError = false),
            powerSaveModeSourceProvider = { PowerSaveModeSource { true } },
            backgroundWorker = BackgroundWorker(executor),
            callback = { callbacks.add(it) },
        )
        val ctx = FlagRecordingContext()
        val intent = object : Intent() {
            override fun getAction(): String = PowerManager.ACTION_POWER_SAVE_MODE_CHANGED
        }

        receiver.onReceive(ctx, intent)
        receiver.unregister(ctx)
        executor.runCurrentlyBlocked()

        assertTrue("Callback must not run after unregister", callbacks.isEmpty())
    }

    // C14 Case 27: concurrent register and unregister does not leave receiver leaked or throw
    @Test
    fun `concurrent register and unregister leaves no registered receiver`() {
        val pool = Executors.newFixedThreadPool(2)
        val error = AtomicReference<Throwable?>()
        try {
            repeat(50) {
                var active = 0
                val lock = Any()
                val ctx = object : ContextWrapper(null) {
                    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
                        synchronized(lock) { active++ }
                        return null
                    }

                    override fun unregisterReceiver(receiver: BroadcastReceiver?) {
                        synchronized(lock) { active-- }
                    }
                }
                val receiver = PowerSaveModeReceiver(
                    errorHandler = FakeErrorHandler(throwOnSdkError = false),
                    powerSaveModeSourceProvider = { PowerSaveModeSource { false } },
                    backgroundWorker = fakeBackgroundWorker(),
                    callback = {},
                    versionChecker = { false },
                )
                val start = CountDownLatch(1)
                val done = CountDownLatch(2)
                pool.submit {
                    try {
                        start.await()
                        receiver.register(ctx)
                    } catch (t: Throwable) {
                        error.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
                pool.submit {
                    try {
                        start.await()
                        receiver.unregister(ctx)
                    } catch (t: Throwable) {
                        error.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
                start.countDown()
                assertTrue(done.await(5, TimeUnit.SECONDS))
                assertEquals(null, error.get())
                assertEquals(0, active)
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
