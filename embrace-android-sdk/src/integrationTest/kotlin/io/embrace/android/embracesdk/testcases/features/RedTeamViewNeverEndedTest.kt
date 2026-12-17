package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.UiRemoteConfig
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.semconv.EmbViewAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * Red-team test: an app that starts a view per screen and never calls endView.
 *
 * Belongs at embrace-android-sdk/src/integrationTest/kotlin/io/embrace/android/embracesdk/testcases/features/.
 * Run with `./gradlew verify --continue`. It uses only API that exists at 9.5.0 too.
 *
 * At 9.5.0 an activity stopping ended every open view, so a view the app never ended was closed when the app left the
 * screen and the next foreground could record new ones. Now such views stay open, and once `fragmentLimit` of them
 * are open every later startView is refused for the rest of the process.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class RedTeamViewNeverEndedTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `views the app never ends do not stop later views from being recorded`() {
        testRule.runTest(
            // three views per session part: the activity's own and two started by the app
            persistedRemoteConfig = RemoteConfig(
                uiConfig = UiRemoteConfig(fragments = 3),
            ),
            testCaseAction = {
                recordSession {
                    embrace.startView("ScreenA")
                    embrace.startView("ScreenB")
                }
                recordSession {
                    embrace.startView("ScreenC")
                }
                recordSession {
                    embrace.startView("ScreenD")
                }
            },
            assertAction = {
                val recorded = getSessionEnvelopes(3).flatMap { it.viewNames() }.toSet()
                assertTrue("ScreenC not recorded: $recorded", "ScreenC" in recorded)
                assertTrue("ScreenD not recorded: $recorded", "ScreenD" in recorded)
            },
        )
    }

    /** The names of every view in the payload, whether it ended in this part or is still open. */
    private fun Envelope<SessionPartPayload>.viewNames(): Set<String> =
        (data.spans.orEmpty() + data.spanSnapshots.orEmpty())
            .mapNotNull { it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) }
            .toSet()

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
