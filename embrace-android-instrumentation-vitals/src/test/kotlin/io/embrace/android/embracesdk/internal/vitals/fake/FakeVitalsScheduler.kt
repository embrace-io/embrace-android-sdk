package io.embrace.android.embracesdk.internal.vitals.fake

import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import io.embrace.android.embracesdk.internal.vitals.VitalsScheduler
import java.util.IdentityHashMap

/**
 * Records what was scheduled and lets the test run the pending settle check. Work for the main thread is posted to the real (paused,
 * under Robolectric) main looper, so it runs when the test idles it, as it would once a busy main thread caught up.
 */
internal class FakeVitalsScheduler : VitalsScheduler {
    private val schedules = IdentityHashMap<Runnable, Long>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    val scheduled: Boolean get() = schedules.isNotEmpty()
    val scheduledTaskCount: Int get() = schedules.size

    override fun post(action: Runnable) = action.run()

    override fun scheduleSettle(delayMs: Long, action: Runnable) {
        schedules[action] = SystemClock.uptimeMillis() + delayMs
    }

    override fun cancelSettle(action: Runnable) {
        schedules.remove(action)
    }

    override fun postToMain(action: Runnable) {
        mainHandler.post(action)
    }

    /**
     * A handler that dispatches each message to [callback] straight away, as [post] runs its action.
     */
    override fun newVitalsHandler(
        callback: Handler.Callback,
    ): Handler = object : Handler(Looper.getMainLooper(), callback) {
        override fun sendMessageAtTime(msg: Message, uptimeMillis: Long): Boolean {
            dispatchMessage(msg)
            return true
        }
    }

    fun runPending() {
        val tasks = schedules.keys.toList()
        schedules.clear()

        tasks.forEach { action ->
            action.run()
        }
    }

    fun runDue(time: Long = SystemClock.uptimeMillis()) {
        val tasks = schedules.filter { (_, scheduledTime) -> scheduledTime <= time }.map { it.key }
        tasks.forEach { schedules.remove(it) }
        tasks.forEach { it.run() }
    }
}
