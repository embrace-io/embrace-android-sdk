package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.SessionPartTimestamps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class SpanAutoTerminationTest(
    private val otelSdkMode: OtelSdkMode,
) {

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()

        private const val ROOT_HANGING_SPAN = "root_a"
        private const val ROOT_START_SPAN = "root_b"
        private const val CHILD_START_SPAN_A = "child_a"
        private const val CHILD_START_SPAN_B = "child_b"
        private const val CHILD_START_SPAN_C = "child_c"
        private const val CHILD_START_SPAN_D = "child_d"
        private const val CHILD_START_SPAN_E = "child_e"
        private const val ROOT_CREATE_SPAN = "root_c"
        private const val ROOT_RECORD_SPAN = "root_d"
        private const val ROOT_RECORD_COMPLETED_SPAN = "root_e"
        private const val ROOT_STOPPED_SPAN = "root_f"
        private const val BG_SPAN = "bg_span"
    }

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    @Suppress("DEPRECATION")
    fun `auto termination feature`() {
        var firstSessionPartTimestamps: SessionPartTimestamps? = null
        var secondSessionPartTimestamps: SessionPartTimestamps? = null
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    bgActivityCapture = true
                )
            ),
            testCaseAction = {
                var hangingSpan: EmbraceSpan? = null

                // first session
                firstSessionPartTimestamps = recordSession {
                    // start a span without auto termination
                    hangingSpan = embrace.startSpan(
                        ROOT_HANGING_SPAN,
                        autoTerminationMode = AutoTerminationMode.None
                    )

                    // start a span with children and auto termination
                    val parent = embrace.startSpan(
                        ROOT_START_SPAN,
                        autoTerminationMode = AutoTerminationMode.OnBackground
                    )
                    embrace.startSpan(
                        CHILD_START_SPAN_A,
                        parent = parent,
                        autoTerminationMode = AutoTerminationMode.OnBackground
                    )
                    val childB = embrace.startSpan(CHILD_START_SPAN_B, parent = parent)
                    embrace.startSpan(CHILD_START_SPAN_C, parent = childB)

                    val childD = embrace.startSpan(CHILD_START_SPAN_D, parent = parent)
                    embrace.startSpan(CHILD_START_SPAN_E, parent = childD)
                    childD?.end()

                    // create a span with auto termination
                    embrace.createSpan(
                        ROOT_CREATE_SPAN,
                        autoTerminationMode = AutoTerminationMode.OnBackground
                    )?.start()

                    // record a span
                    embrace.recordSpan(ROOT_RECORD_SPAN) {
                        embrace.addBreadcrumb("Hello, world!")
                    }

                    // record a completed span
                    embrace.recordCompletedSpan(
                        ROOT_RECORD_COMPLETED_SPAN,
                        clock.now() - 1000,
                        clock.now()
                    )

                    // stop a span with auto termination
                    embrace.createSpan(
                        ROOT_STOPPED_SPAN,
                        autoTerminationMode = AutoTerminationMode.OnBackground
                    )?.apply {
                        start()
                        end()
                    }
                }

                // background activity
                embrace.startSpan(BG_SPAN, autoTerminationMode = AutoTerminationMode.OnBackground)

                // second session
                secondSessionPartTimestamps = recordSession {
                    // stop a span without auto termination
                    hangingSpan?.end()
                }
            },
            assertAction = {
                val message = getSessionEnvelopes(2)
                checkNotNull(firstSessionPartTimestamps).assertFirstSpans(message[0])
                checkNotNull(secondSessionPartTimestamps).assertSecondSpans(message[1])
            }
        )
    }

    private fun SessionPartTimestamps.assertFirstSpans(
        first: Envelope<SessionPartPayload>,
    ) {
        // startSpan() with children
        val rootb = first.findSpanByName(ROOT_START_SPAN)
        assertEquals(endTimeMs.millisToNanos(), rootb.endTimeNanos)

        val childa = first.findSpanByName(CHILD_START_SPAN_A)
        assertEquals(endTimeMs.millisToNanos(), childa.endTimeNanos)

        val childb = first.findSpanByName(CHILD_START_SPAN_B)
        assertEquals(endTimeMs.millisToNanos(), childb.endTimeNanos)

        val childc = first.findSpanByName(CHILD_START_SPAN_C)
        assertEquals(endTimeMs.millisToNanos(), childc.endTimeNanos)

        val childd = first.findSpanByName(CHILD_START_SPAN_D)
        assertEquals(actionTimeMs.millisToNanos(), childd.endTimeNanos)

        val childe = first.findSpanByName(CHILD_START_SPAN_E)
        assertEquals(endTimeMs.millisToNanos(), childe.endTimeNanos)

        // createSpan()
        val rootc = first.findSpanByName(ROOT_CREATE_SPAN)
        assertEquals(endTimeMs.millisToNanos(), rootc.endTimeNanos)

        // recordSpan()
        val rootd = first.findSpanByName(ROOT_RECORD_SPAN)
        assertEquals(rootd.startTimeNanos, rootd.endTimeNanos)

        // recordCompletedSpan()
        val roote = first.findSpanByName(ROOT_RECORD_COMPLETED_SPAN)
        assertNotNull(roote.endTimeNanos)

        // stopped span
        val rootf = first.findSpanByName(ROOT_STOPPED_SPAN)
        assertEquals(rootf.startTimeNanos, rootf.endTimeNanos)

        // non-terminated span
        val hangingSpan =
            checkNotNull(first.data.spanSnapshots?.single { it.name == ROOT_HANGING_SPAN })
        assertNull(hangingSpan.endTimeNanos)
    }

    private fun SessionPartTimestamps.assertSecondSpans(
        second: Envelope<SessionPartPayload>,
    ) {
        val roota = second.findSpanByName(ROOT_HANGING_SPAN)
        assertEquals(actionTimeMs.millisToNanos(), roota.endTimeNanos)

        // spans in background activity are not auto-terminated until the next session ends
        val bgSpan = second.findSpanByName(BG_SPAN)
        assertEquals(endTimeMs.millisToNanos(), bgSpan.endTimeNanos)
    }
}
