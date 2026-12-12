package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.opentelemetry.kotlin.semconv.UserAttributes
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * Red-team reproduction for F53 (first session span has no user.id).
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class RedTeamFirstSessionUserIdTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Suppress("DEPRECATION")
    @Test
    fun `F53 first session part span carries the persisted user id`() {
        testRule.runTest(
            setupAction = {
                seedPersistedSdkState {
                    userId = "customId"
                }
            },
            testCaseAction = {
                recordSession()
                recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                assertEquals("second", "customId", sessions[1].findSessionPartSpan().attributes?.findAttributeValue(UserAttributes.USER_ID))
                assertEquals("first", "customId", sessions[0].findSessionPartSpan().attributes?.findAttributeValue(UserAttributes.USER_ID))
            }
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
