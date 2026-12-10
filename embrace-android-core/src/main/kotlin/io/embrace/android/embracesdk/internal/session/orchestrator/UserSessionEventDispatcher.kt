package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCodeEach
import io.embrace.android.embracesdk.internal.logging.guardUserCode
import io.embrace.android.embracesdk.internal.session.UserSessionListener
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.session.UserSessionEvent
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Delivers user session events on [worker] in the order they were queued, to the listeners registered at delivery.
 * Held until [startDelivering]; nothing is delivered once [close] is called.
 */
internal class UserSessionEventDispatcher(
    private val errorHandler: ErrorHandler,
    private val worker: BackgroundWorker,
) {
    private val listeners = CopyOnWriteArrayList<UserSessionListener>()
    private val lock = Any()

    // null once delivery has started. Read and written under lock
    private var heldEvents: MutableList<UserSessionEvent>? = mutableListOf()

    @Volatile
    private var closed = false

    fun addListener(listener: UserSessionListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: UserSessionListener) {
        listeners.remove(listener)
    }

    fun enqueue(event: UserSessionEvent) {
        synchronized(lock) {
            val held = heldEvents
            if (held != null) {
                held.add(event)
            } else if (!closed) {
                submit(event)
            }
        }
    }

    fun startDelivering() {
        synchronized(lock) {
            val held = heldEvents ?: return
            heldEvents = null
            if (!closed) {
                held.forEach(::submit)
            }
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            heldEvents?.clear()
        }
    }

    // called under lock so the worker delivers events in the order they were queued
    private fun submit(event: UserSessionEvent) {
        worker.submit { deliver(event) }
    }

    private fun deliver(event: UserSessionEvent) {
        if (closed) {
            return
        }
        errorHandler.guardSdkCodeEach(SdkErrorType.UserSessionCallbackFail, listeners) { listener ->
            errorHandler.guardUserCode { listener.onUserSessionEvent(event) }
        }
    }
}
