package io.embrace.android.embracesdk.testcases

import android.app.Activity
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.config.SdkConfig
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.opentelemetry.kotlin.semconv.UserAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric

/**
 * Red-team test: the user id on the session part span that a foreground cold start creates.
 *
 * Belongs at embrace-android-sdk/src/integrationTest/kotlin/io/embrace/android/embracesdk/testcases/.
 * Run with `./gradlew verify --continue`.
 *
 * UserApi.userIdentifier says "It can be set before the SDK starts, and the last value set is applied once it does."
 * On a foreground cold start the initial session part is created, and stamped with user.id, while the SDK starts,
 * before the value buffered ahead of start is drained. The span therefore carries what the previous launch
 * persisted, not what the app set for this launch. The existing test `persisted user id is on the initial session span`
 * starts the process in the background, where the first part is only populated at the later foreground.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class RedTeamPreStartUserIdSessionSpanTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    private lateinit var spanExporter: FakeSpanExporter

    @Before
    fun setup() {
        spanExporter = FakeSpanExporter()
    }

    @Test
    fun `control - a persisted user id is on the session span of a foreground cold start`() {
        testRule.runTest(
            setupAction = {
                foregroundProcessAtStart = true
                seedPersistedSdkState { userId = "previous-launch-user" }
            },
            sdkConfig = { setupExporter() },
            testCaseAction = { recordColdStartSession() },
            assertAction = { assertUserIdOnSessionSpan("previous-launch-user") },
        )
    }

    @Test
    fun `a user id set before start is on the session span of a foreground cold start`() {
        testRule.runTest(
            setupAction = {
                foregroundProcessAtStart = true
            },
            preSdkStartAction = {
                embrace.userIdentifier = "pre-start-user"
            },
            sdkConfig = { setupExporter() },
            testCaseAction = { recordColdStartSession() },
            assertAction = { assertUserIdOnSessionSpan("pre-start-user") },
        )
    }

    @Test
    fun `a user id set before start replaces the persisted one on the session span of a foreground cold start`() {
        testRule.runTest(
            setupAction = {
                foregroundProcessAtStart = true
                seedPersistedSdkState { userId = "previous-launch-user" }
            },
            preSdkStartAction = {
                embrace.userIdentifier = "pre-start-user"
            },
            sdkConfig = { setupExporter() },
            testCaseAction = { recordColdStartSession() },
            assertAction = { assertUserIdOnSessionSpan("pre-start-user") },
        )
    }

    @Test
    fun `a user id cleared before start is not on the session span of a foreground cold start`() {
        testRule.runTest(
            setupAction = {
                foregroundProcessAtStart = true
                seedPersistedSdkState { userId = "previous-launch-user" }
            },
            preSdkStartAction = {
                embrace.userIdentifier = null
            },
            sdkConfig = { setupExporter() },
            testCaseAction = { recordColdStartSession() },
            assertAction = { assertUserIdOnSessionSpan(null) },
        )
    }

    /**
     * The process is in the foreground when the SDK starts, so the initial session part is the foreground one. The
     * launch activity then starts and stops, and the background debounce ends the part.
     */
    private fun recordColdStartSession() {
        val setup = testRule.setup
        setup.getClock().tick(500L)
        val launch = Robolectric.buildActivity(Activity::class.java)
        launch.create().start().resume()
        setup.shadowMainLooper.idle()
        setup.getClock().tick(30_000L)
        launch.pause().stop()
        setup.shadowMainLooper.idle()
        setup.runBackgroundDebounce()
    }

    private fun EmbracePayloadAssertionInterface.assertUserIdOnSessionSpan(expected: String?) {
        val session = getSingleSessionEnvelope()
        // the envelope is built when the part ends, so it has the value this launch set
        assertEquals(expected, session.metadata?.userId)
        assertEquals(
            expected,
            session.findSessionPartSpan().attributes?.findAttributeValue(UserAttributes.USER_ID),
        )
        val exported = spanExporter.exportedSpans.filter { it.name == "emb-session" }
        assertTrue(exported.isNotEmpty())
        exported.forEach { assertEquals(expected, it.attributes[UserAttributes.USER_ID]) }
    }

    private fun SdkConfig.setupExporter() {
        otel {
            addSpanExporter(spanExporter)
        }
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
