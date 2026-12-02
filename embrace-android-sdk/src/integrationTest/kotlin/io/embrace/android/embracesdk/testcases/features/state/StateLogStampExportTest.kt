package io.embrace.android.embracesdk.testcases.features.state

import android.app.ApplicationExitInfo
import io.embrace.android.embracesdk.fakes.TestAeiData
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.fakes.setupFakeAeiData
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.semconv.LogAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager

/**
 * The state a log carries: one packed attribute in Embrace's copy, and a plain attribute for each state on the record an app's
 * own exporters get.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateLogStampExportTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = listOf(Worker.Background.NonIoRegWorker)).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
        }
    }

    private val appLogs = RecordingAppLogExporter()

    @Test
    fun `in the association rendering Embrace's copy is packed and the app's record has plain values`() {
        assertStampForEachReader(rendering = "association")
    }

    @Test
    fun `in the verbose rendering Embrace's copy is packed and the app's record has plain values`() {
        assertStampForEachReader(rendering = "verbose")
    }

    @Test
    fun `app logs claiming a native crash or exit type get the same stamp as the app's ordinary log`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    reportTest("ready")
                    val logger = appLogger()
                    logger.emit(body = "ordinary")
                    logger.emit(body = "typed-native-crash") { setStringAttribute("emb.type", EmbType.System.NativeCrash.value) }
                    logger.emit(body = "typed-exit") { setStringAttribute("emb.type", EmbType.System.Exit.value) }
                }
            },
            assertAction = {
                val stored = getSingleLogEnvelope().data.logs.orEmpty().associateBy { it.body }
                val exported = appLogs.await(3) { it.body in TYPED_BODIES }.associateBy { it.body }
                val ordinary = checkNotNull(stored["ordinary"])
                assertEquals("ready", decodePackedStamp(checkNotNull(ordinary.payloadText(StateAttributeKeys.PACKED))).value("test"))

                listOf("typed-native-crash", "typed-exit").forEach { body ->
                    val log = checkNotNull(stored[body]) { "$body is not in Embrace's payload" }
                    assertEquals(body, ordinary.payloadText(StateAttributeKeys.PACKED), log.payloadText(StateAttributeKeys.PACKED))
                    assertEquals(body, ordinary.payloadText(StateAttributeKeys.SEQ), log.payloadText(StateAttributeKeys.SEQ))
                    val record = checkNotNull(exported[body])
                    assertEquals(body, exported.getValue("ordinary").stamp(), record.stamp())
                }
            },
        )
    }

    @Test
    fun `under the record's attribute limit the stamp keeps its number first and drops values from the end`() {
        var spareRoom = 0
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    reportTest(TestStateValue.SystemValue("generated"))
                    val logger = appLogger()
                    logger.emit(body = "probe")
                    val probe = appLogs.await(1) { it.body == "probe" }.single()
                    val stampSize = probe.attributes.keys.stateStemKeys().size
                    assertTrue(stampSize > KEPT_STAMP_ATTRIBUTES)
                    val sdkAttributes = probe.attributes.size - stampSize
                    spareRoom = RECORD_ATTRIBUTE_LIMIT - sdkAttributes - KEPT_STAMP_ATTRIBUTES
                    logger.emit(body = "crowded") {
                        repeat(spareRoom) { index -> setStringAttribute("own.$index", "value") }
                    }
                }
            },
            assertAction = {
                val stored = getSingleLogEnvelope().data.logs.orEmpty().single { it.body == "crowded" }
                val packed = decodePackedStamp(checkNotNull(stored.payloadText(StateAttributeKeys.PACKED)))
                val expectedOrder = listOf(StateAttributeKeys.SEQ) + expectedPlainStamp(packed).map { it.first }

                val record = appLogs.await(1) { it.body == "crowded" }.single()
                assertEquals(RECORD_ATTRIBUTE_LIMIT, record.attributes.size)
                assertTrue((0 until spareRoom).all { record.attributes.containsKey("own.$it") })
                assertEquals(expectedOrder.take(KEPT_STAMP_ATTRIBUTES), record.attributes.keys.stateStemKeys())
                // the packed text is attached to Embrace's copy after conversion, which is why the attribute limit does not trim it
                assertEquals(stored.payloadText(StateAttributeKeys.SEQ), record.attributes[StateAttributeKeys.SEQ].toString())
            },
        )
    }

    @Config(shadows = [ShadowActivityManager::class])
    @Test
    fun `the exit info log is never stamped`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            setupAction = {
                setupFakeAeiData(listOf(TestAeiData(ApplicationExitInfo.REASON_CRASH, 1, "jvmCrash", "details").toAeiObject()))
            },
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    reportTest("ready")
                    appLogger().emit(body = "after")
                }
            },
            assertAction = {
                // the exit record goes out on its own, ahead of the batch that holds the app's log
                val stored = getLogEnvelopes(2).flatMap { it.data.logs.orEmpty() }
                val exit = stored.single { it.payloadText("emb.type") == EmbType.System.Exit.value }
                assertEquals(emptyList<String>(), exit.attributes.orEmpty().mapNotNull { it.key }.stateStemKeys())
                val after = stored.single { it.body == "after" }
                assertTrue(after.payloadText(StateAttributeKeys.PACKED) != null)

                val exportedExit = appLogs.await(1) { it.attributes["emb.type"] == EmbType.System.Exit.value }.single()
                assertEquals(emptyList<String>(), exportedExit.attributes.keys.stateStemKeys())
                assertEquals("ready", appLogs.await(1) { it.body == "after" }.single().attributes[StateAttributeKeys.VALUE_PREFIX + "test"])
            },
        )
    }

    private fun assertStampForEachReader(rendering: String) {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            setupAction = { stateRenderingSetting = rendering },
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    reportTest("ready")
                    embrace.logInfo("sdk-log")
                    appLogger().emit(body = "app-log") {
                        setStringAttribute("own", "kept")
                        setStringAttribute(StateAttributeKeys.VALUE_PREFIX + "test", "written-by-app")
                        setStringAttribute(StateAttributeKeys.STEM + "custom", "written-by-app")
                    }
                }
            },
            assertAction = { assertStamps(listOf("sdk-log", "app-log")) },
        )
    }

    private fun EmbracePayloadAssertionInterface.assertStamps(bodies: List<String>) {
        val session = getSingleSessionEnvelope()
        val stored = getSingleLogEnvelope().data.logs.orEmpty().filter { it.body in bodies }
        val exported = appLogs.await(bodies.size) { it.body in bodies }.associateBy { it.text(LogAttributes.LOG_RECORD_UID) }
        assertEquals(bodies.size, stored.size)

        stored.forEach { log ->
            val keys = log.attributes.orEmpty().mapNotNull { it.key }
            assertEquals(log.body, listOf(StateAttributeKeys.PACKED, StateAttributeKeys.SEQ), keys.stateStemKeys())
            val packed = decodePackedStamp(checkNotNull(log.payloadText(StateAttributeKeys.PACKED)))
            assertEquals("ready", packed.value("test"))
            val seq = checkNotNull(log.payloadText(StateAttributeKeys.SEQ)).toLong()
            assertTrue(seq >= session.seqOfChange("test", "ready"))

            val record = checkNotNull(exported[log.payloadText(LogAttributes.LOG_RECORD_UID)]) { "${log.body} not exported" }
            assertEquals(seq, record.attributes[StateAttributeKeys.SEQ])
            val plain = expectedPlainStamp(packed)
            assertEquals(listOf(StateAttributeKeys.SEQ) + plain.map { it.first }, record.attributes.keys.stateStemKeys())
            plain.forEach { (key, value) -> assertEquals(key, value, record.text(key)) }
            assertFalse(record.attributes.containsKey(StateAttributeKeys.PACKED))
        }
        assertEquals("kept", stored.single { it.body == "app-log" }.payloadText("own"))
    }

    private fun EmbraceActionInterface.reportTest(value: Any) {
        findDataSource<TestStateDataSource>().onStateChange(value, clock.tick(10))
    }

    private fun EmbraceActionInterface.appLogger(): Logger =
        embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")

    private fun Log.payloadText(key: String): String? = attributes.payloadAttribute(key)

    private fun LogRecordData.text(key: String): String? = attributes[key]?.toString()

    private fun LogRecordData.stamp(): Map<String, Any> = attributes.filterKeys(StateAttributeKeys::isReserved)

    private fun List<StateEntry>.value(name: String): String? =
        firstOrNull { it.name == name }?.value

    private companion object {
        const val RECORD_ATTRIBUTE_LIMIT = 400
        const val KEPT_STAMP_ATTRIBUTES = 3
        val TYPED_BODIES = setOf("ordinary", "typed-native-crash", "typed-exit")
    }
}
