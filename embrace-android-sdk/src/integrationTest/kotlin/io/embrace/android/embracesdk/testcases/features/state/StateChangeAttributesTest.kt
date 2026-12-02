package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class StateChangeAttributesTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule()

    @Test
    fun `a change keeps only the first seven keys its state declared and cannot overwrite its value`() {
        val declaredKeys = listOf(StateAttributeKeys.NEW_VALUE, "emb.state.checkout-step") + (1..9).map { "key$it" }
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val declaration = eventBus.declareState("checkout-step", keys = declaredKeys)
                    eventBus.updateState(
                        declaration = declaration,
                        value = "cart",
                        timeMs = clock.now(),
                        attributes = mapOf(
                            "key1" to "one",
                            "key7" to "seven",
                            "key8" to "eight",
                            "undeclared" to "dropped",
                            StateAttributeKeys.NEW_VALUE to "forged",
                            "emb.state.checkout-step" to "forged",
                        ),
                    )
                }
            },
            assertAction = {
                val change = getSingleSessionEnvelope().stateChangeLog().stateChanges("checkout-step").single()
                assertEquals("cart", change.newValue())
                assertEquals("one", change.attribute("key1"))
                assertEquals("seven", change.attribute("key7"))
                assertNull(change.attribute("key8"))
                assertNull(change.attribute("undeclared"))
                val keys = change.attributes.orEmpty().mapNotNull { it.key }
                assertTrue("$keys", keys.none { it.startsWith(StateAttributeKeys.V1_STEM) })
                val ownKeys = keys.filterNot { it.startsWith(StateAttributeKeys.STEM) }
                assertTrue("$keys", (1..7).map { "key$it" }.containsAll(ownKeys))
            },
        )
    }
}
