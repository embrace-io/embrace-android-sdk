package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.WideLimitStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.packedValues
import io.embrace.android.embracesdk.testframework.assertions.stateRecorderRemoteConfig
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What an app's own span and log processors see of state, and what they cannot do to it.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateAppProcessorTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR)

    @Test
    fun `span retained from onStart exposes end values after it ends in verbose rendering`() {
        var kept: ReadWriteSpan? = null
        val processor = FakeSpanProcessor(onStartAction = { if (it.name == "kept") kept = it })
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(appStateRendering = "verbose")),
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = { embrace.addSpanProcessor(processor) },
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    val span = checkNotNull(embrace.startSpan("kept"))
                    with(checkNotNull(kept).attributes) {
                        assertEquals("a", this["emb.app.state.value.test"])
                        assertTrue(this["emb.app.state.seq"] is Long)
                        assertTrue(keys.none { it.startsWith("emb.app.state.end_") })
                    }
                    findDataSource<WideLimitStateDataSource>().onStateChange("b", clock.now())
                    span.stop()
                }
            },
            assertAction = {
                with(checkNotNull(kept).attributes) {
                    assertEquals("a", this["emb.app.state.value.test"])
                    assertEquals("start", this["emb.app.state.value.test-wide"])
                    assertEquals("b", this["emb.app.state.end_value.test-wide"])
                    assertFalse(containsKey("emb.app.state.end_value.test"))
                    assertEquals((this["emb.app.state.seq"] as Long) + 1, this["emb.app.state.end_seq"])
                }
            },
        )
    }

    @Test
    fun `all span setters reject reserved state keys from processors`() {
        val processor = FakeSpanProcessor(
            onStartAction = { span ->
                if (span.name == "written-to") {
                    WRITES.forEachIndexed { index, write ->
                        write(span, "emb.app.state.spoofed$index")
                        write(span, "app.written$index")
                    }
                    span.setLongAttribute("emb.app.state.seq", SPOOFED_NUMBER)
                }
            },
        )
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = { embrace.addSpanProcessor(processor) },
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    checkNotNull(embrace.startSpan("written-to")).stop()
                }
            },
            assertAction = {
                val sent = getSingleSessionEnvelope().findSpanByName("written-to")
                val keys = checkNotNull(sent.attributes).map { it.key.orEmpty() }
                assertTrue(keys.none { it.startsWith("emb.app.state.spoofed") })
                // the same writes under another key went through, so it was the key that was refused
                assertEquals(WRITES.size, keys.count { it.startsWith("app.written") })
                assertTrue(checkNotNull(sent.attribute("emb.app.state.seq")).toLong() in 1 until SPOOFED_NUMBER)
            },
            otelExportAssertion = {
                val exported = awaitSpans(1) { it.name == "written-to" }.single()
                assertTrue(exported.attributes.asMap().keys.none { it.key.startsWith("emb.app.state.spoofed") })
            },
        )
    }

    @Test
    fun `spoofed crash and exit types on app logs do not suppress the stamp`() {
        val seen = mutableMapOf<String, Map<String, Any>>()
        val processor = FakeLogRecordProcessor(onEmitAction = { seen[it.body.toString()] = it.attributes.toMap() })
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordProcessor(processor) },
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    val logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")
                    CLAIMED_TYPES.forEach { type ->
                        logger.emit(body = type.value) {
                            setStringAttribute(type.key, type.value)
                        }
                    }
                }
            },
            assertAction = {
                val logs = getSingleLogEnvelope()
                CLAIMED_TYPES.forEach { type ->
                    val sent = logs.getLogs { it.body == type.value }.single()
                    assertEquals("a", sent.packedValues()["test"])
                    // the app's own processor, which runs after the SDK's, sees the values on the record
                    assertEquals("a", checkNotNull(seen[type.value])["emb.app.state.value.test"])
                    assertNull(sent.attribute("emb.app.state.value.test"))
                }
            },
        )
    }

    private companion object {
        const val SPOOFED_NUMBER = 999_999L

        val CLAIMED_TYPES = listOf(EmbType.System.NativeCrash, EmbType.System.Exit)

        /** Every call a span has for writing an attribute, each writing under the key it is given. */
        val WRITES: List<ReadWriteSpan.(String) -> Unit> = listOf(
            { key -> setBooleanAttribute(key, true) },
            { key -> setStringAttribute(key, "text") },
            { key -> setLongAttribute(key, 1L) },
            { key -> setDoubleAttribute(key, 1.0) },
            { key -> setBooleanListAttribute(key, listOf(true)) },
            { key -> setStringListAttribute(key, listOf("text")) },
            { key -> setLongListAttribute(key, listOf(1L)) },
            { key -> setDoubleListAttribute(key, listOf(1.0)) },
            { key -> setByteArrayAttribute(key, byteArrayOf(1)) },
            { key -> setAnyValueAttribute(key, AnyValue.StringValue("text")) },
        )
    }
}
