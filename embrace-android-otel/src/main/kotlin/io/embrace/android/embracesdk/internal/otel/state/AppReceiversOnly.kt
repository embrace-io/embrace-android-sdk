package io.embrace.android.embracesdk.internal.otel.state

import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey
import io.opentelemetry.kotlin.context.rootContext

/**
 * Marks a log record as made for the app's own processors and exporters alone, so that it never reaches Embrace's
 * payload. The mark is in the context the record is emitted with, where no app can set or forge it, and not in the
 * record's name or attributes, which an app's own log could share.
 */
internal object AppReceiversOnly {
    val KEY: ContextKey<Boolean> = createContextKey("emb-app-receivers-only")

    /**
     * The context to emit such a record with. It holds no span, as the record belongs to none.
     */
    val CONTEXT: Context = rootContext().set(KEY, true)
}
