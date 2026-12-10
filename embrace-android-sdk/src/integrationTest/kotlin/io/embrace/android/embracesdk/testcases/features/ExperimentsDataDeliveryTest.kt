package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.kotlin.getTracer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class ExperimentsDataDeliveryTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) {
        EmbraceSetupInterface(
            workersToFake = listOf(Worker.Background.NonIoRegWorker),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
        }
    }

    @Test
    fun `session part envelope with experiment records matches golden file`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    diskUsageCapture = false,
                    bgActivityCapture = true,
                ),
            ),
            testCaseAction = {
                recordSession {
                    val trackStartMs = clock.now()
                    embrace.trackExperiment(id = "checkout-flow", variant = "variant-a", startedAtMs = trackStartMs)

                    val flagStartMs = clock.tick()
                    embrace.trackFeatureFlag(id = "dark-mode", variant = "amoled", startedAtMs = flagStartMs)

                    val untrackEndMs = clock.tick()
                    embrace.untrackExperiment("checkout-flow", endedAtMs = untrackEndMs)
                }
            },
            assertAction = {
                validatePayloadAgainstGoldenFile(
                    getSingleSessionEnvelope(),
                    "experiment_session_span.json",
                    // recorded on migration threads, so they may or may not land before init completes
                    ignoredAttributes = setOf(
                        "migration-prefs-duration-ms",
                        "migration-telemetry-move-duration-ms",
                        "migration-delete-legacy-install-state-duration-ms",
                        "migration-delete-legacy-telemetry-duration-ms",
                        "migration-orphan-sweep-duration-ms",
                    ),
                )
            },
        )
    }

    @Test
    fun `log records carry the current experiment records`() {
        var trackStartMs: Long = -1
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    trackStartMs = clock.now()
                    embrace.trackExperiment(id = "checkout-flow", variant = "variant-a", startedAtMs = trackStartMs)
                    embrace.logMessage("log with experiments", Severity.Info)
                    flushLogBatch()
                }
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Log)
                assertEquals(
                    "e:checkout-flow:variant-a:$trackStartMs",
                    log.attributes?.findAttributeValue(EmbCommonAttributes.EMB_EXPERIMENTS),
                )
            },
        )
    }

    @Test
    fun `experiments attribute not on session part span when API not used`() {
        testRule.runTest(
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                val attrs = checkNotNull(getSingleSessionEnvelope().findSessionPartSpan().attributes)
                assertNull(attrs.findAttributeValue(EmbCommonAttributes.EMB_EXPERIMENTS))
            },
        )
    }

    @Test
    fun `cannot add experiments attribute on spans through public API`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    val span = checkNotNull(embrace.startSpan("customer-span"))
                    span.setAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, "spoof")
                    span.end()
                }
            },
            assertAction = {
                val spanAttrs = checkNotNull(getSingleSessionEnvelope().findSpanByName("customer-span").attributes)
                assertNull(spanAttrs.findAttributeValue(EmbCommonAttributes.EMB_EXPERIMENTS))
            },
        )
    }

    @Test
    fun `experiments attribute value is erased if set on a log`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    embrace.logMessage(
                        "loggy log",
                        Severity.Info,
                        mapOf(EmbCommonAttributes.EMB_EXPERIMENTS to "spoof"),
                    )
                    flushLogBatch()
                }
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Log)
                assertEquals("", log.attributes?.findAttributeValue(EmbCommonAttributes.EMB_EXPERIMENTS))
            },
        )
    }

    @Test
    fun `cannot add experiments attribute on spans through the external tracer`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    val tracer = embrace.getOpenTelemetry().getTracer("external-tracer")
                    val span = tracer.startSpan("external-span")
                    span.setStringAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, "spoof")
                    span.end()
                }
            },
            assertAction = {
                val spanAttrs = checkNotNull(getSingleSessionEnvelope().findSpanByName("external-span").attributes)
                assertNull(spanAttrs.findAttributeValue(EmbCommonAttributes.EMB_EXPERIMENTS))
            },
        )
    }

    private fun EmbraceActionInterface.flushLogBatch() {
        clock.tick(LOG_BATCH_FLUSH_MS)
        testRule.setup.getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).moveForwardAndRunBlocked(LOG_BATCH_FLUSH_MS)
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()

        private const val LOG_BATCH_FLUSH_MS = 2000L
    }
}
