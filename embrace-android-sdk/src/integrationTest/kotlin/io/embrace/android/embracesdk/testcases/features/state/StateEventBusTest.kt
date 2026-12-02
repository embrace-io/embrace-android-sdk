package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.state.capture.StateUpdate
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
internal class StateEventBusTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule()

    @Test
    fun `event bus handlers receive every data source update, while the change log lists the resulting changes`() {
        val heard = CopyOnWriteArrayList<StateUpdate>()
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    eventBus.addHandler(StateUpdate.KEY, EventHandler { heard.add(it) })
                    val dataSource = findDataSource<TestStateDataSource>()
                    listOf("first", "second", "third").forEach { dataSource.onStateChange(it, clock.now()) }
                    dataSource.onStateChange("third", clock.now(), emptyMap(), 2)
                }
            },
            assertAction = {
                val testUpdates = heard.filter { it.declaration.name == "test" }
                assertEquals(listOf("first", "second", "third", "third"), testUpdates.map { it.value })
                assertEquals(listOf(0, 0, 0, 2), testUpdates.map { it.drops })
                val listed = getSingleSessionEnvelope().stateChangeLog().stateChanges("test").map { it.newValue() }
                assertEquals(listOf("first", "second", "third"), listed)
            },
        )
    }
}
