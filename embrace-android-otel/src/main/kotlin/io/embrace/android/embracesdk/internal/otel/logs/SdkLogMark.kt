package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.state.DeadProcessStamp
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey
import io.opentelemetry.kotlin.context.rootContext

/**
 * Context entry the SDK attaches to every log it emits: the clock reading at emission, whether the caller supplied the timestamp,
 * the log's [Kind], and, for native crashes, the dead process's state. Records without it come from the app.
 */
class SdkLogMark(
    val loggedAtMs: Long,
    val givenTime: Boolean,
    val kind: Kind,
    val deadProcessState: DeadProcessStamp?,
) {

    /** A context carrying this mark. */
    fun toContext(): Context = rootContext().set(KEY, this)

    /**
     * The kinds of log the SDK makes that are treated apart.
     */
    enum class Kind {
        /** Any log that describes the running process. */
        ORDINARY,

        /** A native crash report, which is about a previous process. */
        NATIVE_CRASH,

        /** An app exit info record, which is about a previous process. */
        EXIT_RECORD,

        /** Replay event, delivered only to app exporters. */
        STATE_EVENT,
    }

    companion object {
        val KEY: ContextKey<SdkLogMark> = createContextKey("embrace-sdk-log-mark")
    }
}
