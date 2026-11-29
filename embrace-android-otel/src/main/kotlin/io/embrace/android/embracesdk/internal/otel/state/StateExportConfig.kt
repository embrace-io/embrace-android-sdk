package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateSource
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey

/**
 * What app-supplied exporters receive of app state: the state number only, or the full values.
 */
enum class StateRendering {
    ASSOCIATION,
    VERBOSE,
    ;

    companion object {

        /**
         * Resolves the rendering at startup. Uses the configured value if valid. Otherwise defaults to association when the app has
         * a log processor or exporter, and to verbose when it only has span ones. Returns null if the app has neither.
         */
        fun resolve(configured: String?, hasLogReceiver: Boolean, hasSpanReceiver: Boolean): StateRendering? = when {
            !hasLogReceiver && !hasSpanReceiver -> null
            configured.equals(CONFIG_ASSOCIATION, ignoreCase = true) -> ASSOCIATION
            configured.equals(CONFIG_VERBOSE, ignoreCase = true) -> VERBOSE
            hasLogReceiver -> ASSOCIATION
            else -> VERBOSE
        }

        const val CONFIG_ASSOCIATION: String = "association"
        const val CONFIG_VERBOSE: String = "verbose"
    }
}

/**
 * How the OpenTelemetry pipeline renders app state. Fixed at startup, and only present when the recorder mode is on.
 *
 * @param stateSource the source logs and spans read state from
 * @param rendering what app-supplied exporters receive, or `null` if the app has no processor or exporter
 * @param appHasLogReceiver whether the app added a log processor or exporter
 */
class StateExportConfig(
    val stateSource: StateSource,
    val rendering: StateRendering?,
    val appHasLogReceiver: Boolean,
)

/**
 * Context key marking a record that only app-supplied processors and exporters receive. Such a record is never stored for
 * Embrace's payload. Records are identified by this key, not by name or attribute.
 */
internal val appOnlyRecordKey: ContextKey<Boolean> = createContextKey("emb-app-only-record")

/**
 * Returns a context, derived from [root], for emitting a record that only app-supplied processors and exporters receive.
 */
fun appOnlyRecordContext(root: Context): Context = root.set(appOnlyRecordKey, true)

internal fun Context.isAppOnlyRecord(): Boolean = get(appOnlyRecordKey) == true
