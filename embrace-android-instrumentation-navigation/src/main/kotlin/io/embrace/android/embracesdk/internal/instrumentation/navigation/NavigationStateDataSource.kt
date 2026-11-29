package io.embrace.android.embracesdk.internal.instrumentation.navigation

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.navigation.CurrentScreen
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.NavigationState
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.NavigationState.Screen
import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv

/**
 * Reports the screen published against [CurrentScreen.KEY] as navigation state, knowing nothing about where it was resolved.
 */
class NavigationStateDataSource(
    private val args: InstrumentationArgs,
    private val activityTracker: AutoCloseable? = null,
) : StateDataSource<Screen>(
    args = args,
    stateTypeFactory = ::NavigationState,
    defaultValue = Screen.Initializing,
    maxTransitions = MAX_NAVIGATION_STATE_TRANSITIONS,
    changeAttributeKeys = CHANGE_ATTRIBUTE_KEYS,
) {

    override fun onDataCaptureEnabled() {
        super.onDataCaptureEnabled()
        args.eventBus.addStateHandler(CurrentScreen.KEY) { current ->
            onStateChange(newState = current.screen, transitionTimeMs = current.sinceMs)
        }
    }

    override fun onDataCaptureDisabled() {
        activityTracker?.close()
    }

    override fun outgoingValueAttributes(value: Screen): Map<String, String> {
        if (value is SystemStateValue) {
            // no app screen was showing: collect only to discard what accrued, so it isn't attributed to the next screen
            args.navigationTrackingService.collectScreenAttributes { _, _ -> }
            return emptyMap()
        }
        val attributes = mutableMapOf<String, String>()
        args.navigationTrackingService.collectScreenAttributes(attributes::set)
        return attributes
    }

    override fun attributesOfValueBeingLeft(value: StateValue): Map<String, String> {
        if (value.generated) {
            // no app screen was showing: collect only to discard what accrued, so it isn't attributed to the next screen
            args.navigationTrackingService.collectScreenAttributes { _, _ -> }
            return emptyMap()
        }
        val attributes = mutableMapOf<String, String>()
        args.navigationTrackingService.collectScreenAttributes(attributes::set)
        return attributes
    }

    companion object {
        private const val MAX_NAVIGATION_STATE_TRANSITIONS = 1000

        /**
         * What a change of screen may carry of the screen being left: the frames it dropped and the frames it was
         * expected to draw while it was showing.
         */
        @OptIn(ExperimentalSemconv::class)
        private val CHANGE_ATTRIBUTE_KEYS = listOf(
            EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES,
            EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES,
        )
    }
}
