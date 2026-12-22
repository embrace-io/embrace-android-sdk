package io.embrace.android.embracesdk.internal.arch.screen

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * The kind of source a screen comes from. Each source identifies its screens by the Activity they are shown in, having at
 * most one open screen per Activity at a time.
 */
enum class ScreenSource(val value: String) {
    /**
     * An Activity, named by itself.
     */
    Activity("activity"),

    /**
     * A navigation library within an Activity, such as androidx-navigation.
     */
    Navigation("navigation"),
}

/**
 * A screen named [name] has started being shown by [source] as the screen identified by [screenId] (the Activity it is shown in).
 *
 * Screens from different sources can be open at once, such as an Activity and the navigation destination shown within it.
 * The source emits a matching [ScreenStop] for the same [source] and [screenId], with the same [screenTag], when the screen stops.
 *
 * [screenTag] is an object the source chose to stand for the screen, such as its Activity, so a consumer can line a start up with its
 * stop without knowing anything else about the screen. It may be an Activity or other object with a lifecycle, so a consumer must
 * only ever hold it weakly. It is null when the source has no such object, in which case its start and stop can't be lined up.
 *
 * [navigationStartUptimeMs] is when the navigation to the screen began, in milliseconds on the `SystemClock.uptimeMillis`
 * timebase, for a source that knows it. It is null when the screen was returned to rather than navigated to, and for a source that
 * doesn't report it.
 */
data class ScreenStart(
    val name: String,
    val source: ScreenSource,
    val screenId: Int,
    val timestampMs: Long,
    val screenTag: Any?,
    val navigationStartUptimeMs: Long? = null,
) {
    companion object {
        /**
         * The channel every screen start is emitted on.
         */
        val KEY: EventKey<ScreenStart> = EventKey()
    }
}

/**
 * The screen open for [source] as the screen identified by [screenId] has stopped being shown. [screenTag] is the object its
 * [ScreenStart] carried; see [ScreenStart.screenTag].
 *
 * While it is delivered, handlers can write attributes summarizing the screen with [setAttribute]. Handlers run one after another on
 * the emitting thread, and the attributes are read once every handler has run, so a handler should write only while it handles the
 * event. Nothing else touches them, so they need no synchronization.
 */
class ScreenStop(
    val source: ScreenSource,
    val screenId: Int,
    val timestampMs: Long,
    val reason: Reason,
    val screenTag: Any?,
) {

    // Written and read only on the emitting thread, while and after the event is delivered.
    private val screenAttributes = LinkedHashMap<String, Any>()

    /**
     * Sets an attribute on the screen, replacing any earlier value for [key]. [value] is recorded as its own type rather than as a
     * string.
     */
    fun setAttribute(key: String, value: Any) {
        screenAttributes[key] = value
    }

    /**
     * Returns what has been written with [setAttribute], to read once every handler has run.
     */
    fun writtenAttributes(): Map<String, Any> = screenAttributes

    /**
     * Why the screen stopped.
     */
    enum class Reason(val value: String) {
        /**
         * Its source replaced it with another screen.
         */
        Navigated("navigated"),

        /**
         * The Activity it was shown in stopped being shown.
         */
        Hidden("hidden"),
    }

    companion object {
        /**
         * The channel every screen stop is emitted on.
         */
        val KEY: EventKey<ScreenStop> = EventKey()
    }
}
