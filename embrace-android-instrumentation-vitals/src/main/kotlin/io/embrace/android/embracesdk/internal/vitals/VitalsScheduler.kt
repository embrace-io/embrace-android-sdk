package io.embrace.android.embracesdk.internal.vitals

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode

internal interface VitalsScheduler {
    fun post(action: Runnable)
    fun scheduleSettle(delayMs: Long, action: Runnable)
    fun cancelSettle(action: Runnable)

    /**
     * Runs [action] on the main thread, after whatever the main thread is already doing. Called on the Vitals thread.
     */
    @WorkerThread
    fun postToMain(action: Runnable)

    /**
     * A [Handler] on the Vitals thread that dispatches its messages to [callback], for a component that hops onto the Vitals thread
     * often enough that each hop should be a pooled [Message] rather than a [Runnable]. As with [post], a message sent once the
     * scheduler has stopped is dropped, and anything [callback] throws is tracked without killing the thread.
     */
    fun newVitalsHandler(callback: Handler.Callback): Handler
}

internal class HandlerVitalsScheduler(private val errorHandler: ErrorHandler) : VitalsScheduler {

    /**
     * Handler backed by the dedicated vitals thread. Valid only after [start]; also used by
     * the data source for the frame-metrics and display-change callbacks so everything shares one thread.
     * Catches anything thrown by dispatched work so it can't kill the thread or the app.
     */
    lateinit var handler: Handler
        private set

    private var thread: HandlerThread? = null

    // Created on the first main-thread post rather than with the scheduler, to keep it off the startup path. Only touched on the
    // Vitals thread.
    private var mainHandler: Handler? = null

    @Volatile
    private var stopped = false

    /**
     * Starts the backing thread and prepares its [handler].
     */
    fun start() {
        val thread = HandlerThread(HANDLER_THREAD_NAME).apply { start() }
        this.thread = thread
        handler = object : Handler(thread.looper) {
            override fun dispatchMessage(msg: Message) {
                errorHandler.guardSdkCode(SdkErrorType.UiCallbackFail) { super.dispatchMessage(msg) }
            }
        }
    }

    /**
     * Stops the backing thread. Later calls to schedule work are dropped rather than posted to a dead thread.
     */
    fun stop() {
        stopped = true
        thread?.quitSafely()
        thread = null
    }

    override fun post(action: Runnable) {
        if (!stopped) {
            handler.post(action)
        }
    }

    override fun scheduleSettle(delayMs: Long, action: Runnable) {
        if (!stopped) {
            handler.removeCallbacks(action)
            handler.postDelayed(action, delayMs)
        }
    }

    override fun cancelSettle(action: Runnable) {
        handler.removeCallbacks(action)
    }

    @WorkerThread
    override fun postToMain(action: Runnable) {
        if (!stopped) {
            val main = mainHandler ?: Handler(Looper.getMainLooper()).also { mainHandler = it }
            main.post(action)
        }
    }

    /**
     * Valid only after [start].
     */
    override fun newVitalsHandler(callback: Handler.Callback): Handler = VitalsHandler(handler.looper, callback)

    /**
     * Drops what's sent once stopped, and guards what it dispatches, like [handler].
     */
    private inner class VitalsHandler(looper: Looper, callback: Callback) : Handler(looper, callback) {
        override fun sendMessageAtTime(msg: Message, uptimeMillis: Long): Boolean =
            !stopped && super.sendMessageAtTime(msg, uptimeMillis)

        override fun dispatchMessage(msg: Message) {
            errorHandler.guardSdkCode(SdkErrorType.UiCallbackFail) { super.dispatchMessage(msg) }
        }
    }

    private companion object {
        const val HANDLER_THREAD_NAME = "emb-vitals"
    }
}
