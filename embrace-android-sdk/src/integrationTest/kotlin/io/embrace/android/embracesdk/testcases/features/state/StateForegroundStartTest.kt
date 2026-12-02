package io.embrace.android.embracesdk.testcases.features.state

import androidx.lifecycle.Lifecycle
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A process the SDK finds already in the foreground as it starts, as where an activity started before the SDK did.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateForegroundStartTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = listOf(Worker.Background.NonIoRegWorker)).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            fakeLifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_START)
        }
    }

    @Test
    fun `its first part opens before any state has a value, so every first value is a listed change`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                findDataSource<TestStateDataSource>().onStateChange("in-first-part", clock.tick(10))
                clock.tick(1_000)
                testRule.setup.fakeLifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.stateChangeLog()

                assertEquals("0", changeLog.attribute(StateAttributeKeys.INITIAL_SEQ))
                assertTrue(changeLog.attributes.orEmpty().none { it.key?.startsWith(StateAttributeKeys.INITIAL_VALUE_PREFIX) == true })
                assertEquals(listOf("UNKNOWN", "in-first-part"), changeLog.stateChanges(TEST_STATE).map { it.newValue() })
                assertNull(envelope.findSessionPartSpan().attribute(StateAttributeKeys.SEQ))
            },
        )
    }

    private companion object {
        const val TEST_STATE = "test"
    }
}
