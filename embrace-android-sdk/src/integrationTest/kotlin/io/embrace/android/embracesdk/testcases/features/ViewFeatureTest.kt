package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbViewAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class ViewFeatureTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `view feature`() {
        var startTimeMs: Long = 0

        testRule.runTest(
            testCaseAction = {
                recordSession {
                    startTimeMs = clock.now()
                    embrace.startView("MyView")
                    clock.tick(1000L)
                    embrace.startView("AnotherView")
                    clock.tick(2000L)
                    embrace.endView("MyView")
                    embrace.endView("AnotherView")
                }
            },
            assertAction = {
                val viewSpans = getSingleSessionEnvelope().findSpansOfType(EmbType.Ux.View)
                assertEquals(3, viewSpans.size)

                with(viewSpans.single { it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) == "MyView" }) {
                    assertEquals(startTimeMs, startTimeNanos?.nanosToMillis())
                    assertEquals(startTimeMs + 3000L, endTimeNanos?.nanosToMillis())
                    assertEquals("true", attributes?.findAttributeValue(EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION))
                }

                with(viewSpans.single { it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) == "AnotherView" }) {
                    assertEquals(startTimeMs + 1000L, startTimeNanos?.nanosToMillis())
                    assertEquals(startTimeMs + 3000L, endTimeNanos?.nanosToMillis())
                    assertEquals("true", attributes?.findAttributeValue(EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION))
                }

                val autoInstrumentedViewSpan =
                    viewSpans.single { it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) == "android.app.Activity" }
                assertNotNull(autoInstrumentedViewSpan)
                assertNull(autoInstrumentedViewSpan.attributes?.findAttributeValue(EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION))
            },
            otelExportAssertion = {
                val manualViews = awaitSpansWithType(3, EmbType.Ux.View)
                    .map { span -> span.attributes.asMap().mapKeys { it.key.key } }
                    .filter { it[EmbViewAttributes.VIEW_NAME] != "android.app.Activity" }
                assertEquals(2, manualViews.size)
                manualViews.forEach { assertEquals(true, it[EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION]) }
            },
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
