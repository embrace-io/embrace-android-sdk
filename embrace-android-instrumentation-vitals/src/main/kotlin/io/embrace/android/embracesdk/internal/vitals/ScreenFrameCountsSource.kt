package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.internal.arch.navigation.ScreenAttributesSource
import io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes

/**
 * Writes the dropped and expected frames on each screen as it's left, counted from when the previous screen was left.
 */
internal class ScreenFrameCountsSource(
    private val collector: VitalsCollector,
) : ScreenAttributesSource {

    // screen attributes are written one transition at a time, so this needs no lock
    @Volatile
    private var start = FrameCounts.ZERO

    override fun writeAttributes(setAttribute: (key: String, value: Any) -> Unit) {
        val now = collector.frameCounts()
        val counts = now - start
        start = now
        setAttribute(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES, counts.dropped)
        setAttribute(EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES, counts.expected)
    }
}
