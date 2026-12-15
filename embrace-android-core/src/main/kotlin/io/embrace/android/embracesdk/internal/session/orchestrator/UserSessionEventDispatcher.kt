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
 * Queued events wait for [submitPending], so a transition can queue them partway and hand them over once it has finished.
 * Nothing is handed over before [startDelivering], and nothing is delivered once [close] is called.
 */
internal class UserSessionEventDispatcher(
    private val errorHandler: ErrorHandler,
    private val worker: BackgroundWorker,
) {
    private val listeners = CopyOnWriteArrayList<UserSessionListener>()
    private val lock = Any()

    // read and written under lock
    private val pendingEvents = mutableListOf<UserSessionEvent>()
    private var delivering = false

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
            if (!closed) {
                pendingEvents.add(event)
            }
        }
    }

    fun submitPending() {
        synchronized(lock) {
            if (delivering && !closed) {
                val events = pendingEvents.toList()
                pendingEvents.clear()
                events.forEach(::submit)
            }
        }
    }

    fun startDelivering() {
        synchronized(lock) {
            delivering = true
        }
        submitPending()
    }

    fun close() {
        synchronized(lock) {
            closed = true
            pendingEvents.clear()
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
