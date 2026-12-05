package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.snapshot.DeadProcessStamp
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.context.rootContext

/**
 * Makes the context each of the SDK's own logs is emitted with: the current one, so that a log made inside a span
 * is still tied to it, with the SDK's mark added.
 */
class SdkLogContexts {

    private val root = rootContext()

    // most logs are made with no span current, and those share one context for each mark
    private val rootLoggedNow = root.set(SdkLogMark.KEY, LOGGED_NOW)
    private val rootGivenTime = root.set(SdkLogMark.KEY, GIVEN_TIME)

    fun contextFor(givenTime: Boolean, aboutProcess: DeadProcessStamp?): Context {
        val current = currentContext()
        return when {
            aboutProcess != null -> current.set(SdkLogMark.KEY, SdkLogMark(givenTime, aboutProcess))
            current !== root -> current.set(SdkLogMark.KEY, if (givenTime) GIVEN_TIME else LOGGED_NOW)
            givenTime -> rootGivenTime
            else -> rootLoggedNow
        }
    }

    private companion object {
        val LOGGED_NOW = SdkLogMark(givenTime = false, aboutProcess = null)
        val GIVEN_TIME = SdkLogMark(givenTime = true, aboutProcess = null)
    }
}
