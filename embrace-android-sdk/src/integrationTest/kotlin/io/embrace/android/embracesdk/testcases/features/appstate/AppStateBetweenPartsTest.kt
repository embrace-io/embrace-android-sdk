package io.embrace.android.embracesdk.testcases.features.appstate

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateBetweenPartsTest(private val otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) { appStateSetup() }

    @Test
    fun `changes made while no part runs are counted in the next part, which opens with the latest value and does not list them`() {
        assumeRecordedState(otelSdkMode)
        val gapValues = listOf("gap1", "gap2", "gap3")
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession { source.onStateChange("in-first", clock.now()) }
                gapValues.forEach {
                    clock.tick(100)
                    source.onStateChange(it, clock.now())
                }
                clock.tick(100)
                recordSession { source.onStateChange("in-second", clock.now()) }
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val first = parts[0].changeLog()
                val second = parts[1].changeLog()

                assertEquals(gapValues.size.toString(), second.attr(AppStateKeys.NOT_IN_SESSION_COUNT + "test"))
                assertEquals("gap3", second.attr(AppStateKeys.INITIAL_VALUE + "test"))
                assertTrue(checkNotNull(second.attr(AppStateKeys.INITIAL_SEQ)).toLong() >= gapValues.size)
                assertEquals(listOf("in-second"), second.listedChanges().filter { it.name == "test" }.map { it.value })
                assertEquals(listOf("in-first"), first.listedChanges().filter { it.name == "test" }.map { it.value })

                val notInSession = second.attributes.orEmpty()
                    .filter { it.key?.startsWith(AppStateKeys.NOT_IN_SESSION_COUNT) == true }
                    .sumOf { checkNotNull(it.data).toLong() }
                val firstDropped = first.attr(AppStateKeys.DROPPED_CHANGES)?.toLong() ?: 0L
                assertEquals(
                    checkNotNull(first.attr(AppStateKeys.INITIAL_SEQ)).toLong() + first.listedChanges().size + firstDropped,
                    checkNotNull(second.attr(AppStateKeys.INITIAL_SEQ)).toLong() - notInSession,
                )
            },
        )
    }

    @Test
    fun `a part that starts with no state values lists first values from sequence one and emits no snapshot event`() {
        assumeRecordedState(otelSdkMode)
        var foregroundStartNanos = 0L
        var backgroundStartNanos = 0L
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = true)),
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                embrace.logInfo("early log")
                recordSession {
                    clock.tick(10)
                    source.onStateChange("foreground-value", clock.now())
                    embrace.logInfo("session log")
                }
            },
            assertAction = {
                val background = getSessionEnvelopes(1, ProcessState.BACKGROUND).single()
                val foreground = getSessionEnvelopes(1).single()
                backgroundStartNanos = checkNotNull(background.findSessionPartSpan().startTimeNanos)
                foregroundStartNanos = checkNotNull(foreground.findSessionPartSpan().startTimeNanos)

                val opening = background.changeLog()
                assertEquals("0", opening.attr(AppStateKeys.INITIAL_SEQ))
                assertEquals(
                    emptyList<String>(),
                    opening.attributes.keys().filter { it.startsWith(AppStateKeys.INITIAL_VALUE) },
                )
                val firstValues = opening.listedChanges()
                assertEquals((1L..firstValues.size).toList(), firstValues.map { it.seq })
                val stateNames = firstValues.map { it.name }.distinct()
                assertEquals("UNKNOWN", firstValues.first { it.name == "test" }.value)
                assertTrue(stateNames.containsAll(listOf("test", "network")))

                // the part that follows opens with every value
                val later = foreground.changeLog()
                assertEquals(
                    stateNames.toSet(),
                    later.attributes.keys().filter { it.startsWith(AppStateKeys.INITIAL_VALUE + "") && !it.contains("_type.") }
                        .map { it.removePrefix(AppStateKeys.INITIAL_VALUE) }.toSet(),
                )

                val logs = getDeliveredLogs(2) { it.body == "early log" || it.body == "session log" }
                logs.forEach { log ->
                    assertEquals(
                        "stamp of ${log.body} holds every state",
                        stateNames.toSet(),
                        unpack(checkNotNull(log.attr(AppStateKeys.PACKED))).keys,
                    )
                }
            },
            otelExportAssertion = {
                awaitLogs(1) { it.isStateEvent(AppStateKeys.SNAPSHOT_EVENT) && it.timestampEpochNanos == foregroundStartNanos }
                awaitLogs(0) { it.isStateEvent(AppStateKeys.SNAPSHOT_EVENT) && it.timestampEpochNanos == backgroundStartNanos }
            },
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
