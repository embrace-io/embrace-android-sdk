@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.instrumentation.network.NetworkStateDataSource
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.state.StateV2Constants
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.semconv.LogAttributes
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class StateV2OtelIntegrationTest {

    private lateinit var setupInterface: EmbraceSetupInterface

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(
            workersToFake = listOf(
                Worker.Background.NonIoRegWorker,
                Worker.Background.SessionPersistenceWorker,
                Worker.Background.IoRegWorker,
                Worker.Background.StateReplayWorker,
            ),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.IoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = false
            setupInterface = this
        }
    }

    private val v2RemoteConfig = RemoteConfig(
        pctStateCaptureEnabledV2 = 100f,
        pctStateV2Enabled = 100f,
        pctMultiFilePersistenceEnabled = 100f,
    )

    @Test
    fun `span linking places past spans within 64 snapshot window and leaves older spans unlinked`() {
        val spanExporter = FakeSpanExporter()
        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            preSdkStartAction = {
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    val testSource = findDataSource<TestStateDataSource>()
                    clock.tick(10L)
                    val tEarly = clock.now()
                    testSource.onStateChange("s1", tEarly)

                    clock.tick(10L)
                    val tMid = clock.now()
                    testSource.onStateChange("s2", tMid)

                    // Recorded after the fact inside the window, with start tying change s1 and end tying s2
                    clock.tick(10L)
                    embrace.recordCompletedSpan("past-in-window", tEarly, tMid)

                    // Push tEarly out of the 64-snapshot window
                    repeat(70) { i ->
                        clock.tick(1L)
                        testSource.onStateChange("push-$i", clock.now())
                    }
                    // Start older than window -> completely unlinked (no seq and no end_seq)
                    embrace.recordCompletedSpan("past-older-than-window", tEarly, clock.now())

                    // Start inside window (after push-69), end older than window isn't possible with start<=end,
                    // so start before pushes at tEarly+1 (older) is unlinked; verify span with no change has seq only
                    val quiet = checkNotNull(embrace.startSpan("quiet-span"))
                    clock.tick(5L)
                    quiet.stop()
                }
            },
            assertAction = {
                val spans = getSingleSessionEnvelope().data.spans.orEmpty()
                val pastInWindow = spans.single { it.name == "past-in-window" }
                val startSeq = checkNotNull(pastInWindow.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ)).toLong()
                val endSeq = checkNotNull(pastInWindow.attributes?.findAttributeValue(StateV2Constants.ATTR_END_SEQ)).toLong()
                assertEquals(startSeq + 1L, endSeq)

                val pastOlder = spans.single { it.name == "past-older-than-window" }
                assertNull(pastOlder.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ))
                assertNull(pastOlder.attributes?.findAttributeValue(StateV2Constants.ATTR_END_SEQ))

                val quiet = spans.single { it.name == "quiet-span" }
                assertNotNull(quiet.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ))
                assertNull(quiet.attributes?.findAttributeValue(StateV2Constants.ATTR_END_SEQ))

                // External exporter gets whole-number Longs for seq/end_seq and NO verbose values in association rendering
                val exportedInWindow = spanExporter.exportedSpans.single { it.name == "past-in-window" }
                assertEquals(startSeq, exportedInWindow.attributes[StateV2Constants.ATTR_SEQ])
                assertEquals(endSeq, exportedInWindow.attributes[StateV2Constants.ATTR_END_SEQ])
                assertTrue(
                    exportedInWindow.attributes.keys.none {
                        it.startsWith(StateV2Constants.PREFIX_VALUE) || it.startsWith(StateV2Constants.PREFIX_END_VALUE)
                    },
                )
                assertTrue(spanExporter.exportedSpans.all { it.events.size <= 128 })
            },
        )
    }

    @Test
    fun `span only app defaults to verbose rendering while Embrace payload carries no verbose values`() {
        val spanExporter = FakeSpanExporter()
        val retainedStartSpans = mutableMapOf<String, ReadWriteSpan>()
        val endedSpans = mutableMapOf<String, SpanData>()
        val customProcessor = object : SpanProcessor {
            override fun onStart(span: ReadWriteSpan, parentContext: Context) {
                retainedStartSpans[span.name] = span
            }

            override fun onEnding(span: ReadWriteSpan) {}

            override fun onEnd(span: ReadableSpan) {
                endedSpans[span.name] = span.toSpanData()
            }

            override fun isStartRequired(): Boolean = true
            override fun isEndRequired(): Boolean = true
            override fun isOnEndingRequired(): Boolean = false
            override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
            override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
        }

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            registerDefaultExporters = false,
            preSdkStartAction = {
                embrace.addSpanExporter(spanExporter)
                embrace.addSpanProcessor(customProcessor)
            },
            testCaseAction = {
                recordSession {
                    val network = findDataSource<NetworkStateDataSource>()
                    clock.tick(5L)
                    network.onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))

                    val span = checkNotNull(embrace.startSpan("verbose-tracked"))
                    clock.tick(5L)
                    network.onNetworkConnectivityStatusChanged(ConnectivityStatus.None)
                    span.stop()

                    // Discarded span's retained start wrapper keeps showing start values
                    val discarded = checkNotNull(embrace.startSpan("verbose-discarded"))
                    clock.tick(5L)
                    network.onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))
                    (discarded as io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan).discard()
                }
            },
            assertAction = {
                // Embrace payload span carries link only, NEVER verbose values
                val embraceSpan = getSingleSessionEnvelope().data.spans.orEmpty().single { it.name == "verbose-tracked" }
                assertNotNull(embraceSpan.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ))
                assertNotNull(embraceSpan.attributes?.findAttributeValue(StateV2Constants.ATTR_END_SEQ))
                assertNull(embraceSpan.attributes?.findAttributeValue("${StateV2Constants.PREFIX_VALUE}network"))
                assertNull(embraceSpan.attributes?.findAttributeValue("${StateV2Constants.PREFIX_END_VALUE}network"))

                // External span exporter receives start values and differing end values only
                val exported = spanExporter.exportedSpans.single { it.name == "verbose-tracked" }
                assertEquals("wifi", exported.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertEquals("none", exported.attributes["${StateV2Constants.PREFIX_END_VALUE}network"])
                // Unchanged state (power) has start value and NO end value
                assertNotNull(exported.attributes["${StateV2Constants.PREFIX_VALUE}power"])
                assertNull(exported.attributes["${StateV2Constants.PREFIX_END_VALUE}power"])

                // Span retained from onStart shows end values too once ended, and its toSpanData() copy agrees
                val retained = checkNotNull(retainedStartSpans["verbose-tracked"])
                assertEquals("wifi", retained.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertEquals("none", retained.attributes["${StateV2Constants.PREFIX_END_VALUE}network"])
                assertEquals("none", retained.toSpanData().attributes["${StateV2Constants.PREFIX_END_VALUE}network"])

                // onEnd callback also observed verbose start and end values
                val onEndTracked = checkNotNull(endedSpans["verbose-tracked"])
                assertEquals("wifi", onEndTracked.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertEquals("none", onEndTracked.attributes["${StateV2Constants.PREFIX_END_VALUE}network"])

                // Discarded span's retained start wrapper still shows start values and no end values
                val retainedDiscarded = checkNotNull(retainedStartSpans["verbose-discarded"])
                assertEquals("none", retainedDiscarded.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertNull(retainedDiscarded.attributes["${StateV2Constants.PREFIX_END_VALUE}network"])
            },
        )
    }

    @Test
    fun `explicit verbose config sends full state values on change events and spans for log and span receivers`() {
        val logExporter = FakeLogRecordExporter()
        val spanExporter = FakeSpanExporter()
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(appStateRendering = "verbose"),
            ),
            persistedRemoteConfig = v2RemoteConfig,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    val network = findDataSource<NetworkStateDataSource>()
                    clock.tick(5L)
                    network.onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))
                    embrace.logMessage("verbose-customer-log", Severity.INFO)
                    val span = checkNotNull(embrace.startSpan("explicit-verbose-span"))
                    clock.tick(5L)
                    network.onNetworkConnectivityStatusChanged(ConnectivityStatus.None)
                    span.stop()
                }
            },
            assertAction = {
                val exportedSpan = spanExporter.exportedSpans.single { it.name == "explicit-verbose-span" }
                assertEquals("wifi", exportedSpan.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertEquals("none", exportedSpan.attributes["${StateV2Constants.PREFIX_END_VALUE}network"])

                // Customer log in verbose rendering carries plain attributes for every state and never packed form
                val customerLog = logExporter.exportedLogs.single { it.body == "verbose-customer-log" }
                assertEquals("wifi", customerLog.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertNotNull(customerLog.attributes["${StateV2Constants.PREFIX_VALUE}power"])
                assertNotNull(customerLog.attributes["${StateV2Constants.PREFIX_VALUE}screen-automatic"])
                assertNull(customerLog.attributes[StateV2Constants.ATTR_PACKED])
                assertTrue(logExporter.exportedLogs.none { it.attributes.containsKey(StateV2Constants.ATTR_PACKED) })

                val changeEvent = logExporter.exportedLogs.last {
                    it.eventName == StateV2Constants.EVENT_NAME_CHANGE &&
                        it.attributes[StateV2Constants.ATTR_NAME] == "network"
                }
                assertEquals("none", changeEvent.attributes[StateV2Constants.ATTR_NEW_VALUE])
                assertEquals("wifi", changeEvent.attributes[StateV2Constants.ATTR_PREVIOUS_VALUE])
                assertEquals("none", changeEvent.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertNotNull(changeEvent.attributes["${StateV2Constants.PREFIX_VALUE}power"])
                assertNotNull(changeEvent.attributes["${StateV2Constants.PREFIX_VALUE}screen-automatic"])
                assertNotNull(changeEvent.attributes[LogAttributes.LOG_RECORD_UID])
                assertNull(changeEvent.attributes[EmbSessionAttributes.EMB_SESSION_PART_ID])
                assertNull(changeEvent.attributes[EmbSessionAttributes.EMB_USER_SESSION_ID])
                assertEquals(SeverityNumber.INFO, changeEvent.severityNumber)
                assertEquals("INFO", changeEvent.severityText)
                assertNull(changeEvent.body)
                assertFalse(changeEvent.spanContext.isValid)
                assertEquals(StateV2Constants.ENTITY_TYPE_PROCESS, changeEvent.attributes[StateV2Constants.ATTR_ENTITY_TYPE])
                assertNotNull(changeEvent.attributes[StateV2Constants.ATTR_ENTITY_ID])

                // Snapshot event emitted when part opens with values carries every state's value
                val snapshots = logExporter.exportedLogs.filter { it.eventName == StateV2Constants.EVENT_NAME_SNAPSHOT }
                assertTrue(snapshots.isNotEmpty())
                val firstSnapshot = snapshots.first()
                assertNotNull(firstSnapshot.attributes[LogAttributes.LOG_RECORD_UID])
                assertNull(firstSnapshot.attributes[EmbSessionAttributes.EMB_SESSION_PART_ID])
                assertNotNull(firstSnapshot.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertNotNull(firstSnapshot.attributes["${StateV2Constants.PREFIX_VALUE}power"])
                assertNotNull(firstSnapshot.attributes["${StateV2Constants.PREFIX_VALUE}screen-automatic"])
            },
        )
    }

    @Test
    fun `reserved app state stem is refused across every span and log setter and stripped from app logs while events and links keep it`() {
        val logExporter = FakeLogRecordExporter()
        val spanExporter = FakeSpanExporter()
        val processorSawEnd = mutableListOf<ReadableSpan>()
        val writingSpanProcessor = object : SpanProcessor {
            override fun onStart(span: ReadWriteSpan, parentContext: Context) {
                attemptAllTenSetters(span, prefix = "emb.app.state.start_")
                span.setStringAttribute("allowed.start", "ok")
            }

            override fun onEnding(span: ReadWriteSpan) {
                attemptAllTenSetters(span, prefix = "emb.app.state.ending_")
                span.setStringAttribute("allowed.ending", "ok")
            }

            override fun onEnd(span: ReadableSpan) {
                processorSawEnd.add(span)
            }

            override fun isStartRequired(): Boolean = true
            override fun isEndRequired(): Boolean = true
            override fun isOnEndingRequired(): Boolean = true
            override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
            override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
        }
        val downstreamLogRecords = mutableListOf<io.opentelemetry.kotlin.logging.data.LogRecordData>()
        val writingLogProcessor = object : LogRecordProcessor {
            override fun onEmit(log: ReadWriteLogRecord, context: Context) {
                attemptAllTenSetters(log, prefix = "emb.app.state.logproc_")
                log.setStringAttribute("${StateV2Constants.PREFIX_VALUE}network", "tampered")
                log.setLongAttribute(StateV2Constants.ATTR_SEQ, 999_999L)
                log.removeAttribute("${StateV2Constants.PREFIX_VALUE}network")
                log.removeAttribute(StateV2Constants.ATTR_SEQ)
                log.setStringAttribute("allowed.logproc", "ok")
                log.removeAttribute("app.removable")
            }

            override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
            override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
        }
        val observingLogProcessor = object : LogRecordProcessor {
            override fun onEmit(log: ReadWriteLogRecord, context: Context) {
                downstreamLogRecords.add(log.toLogRecordData())
            }

            override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
            override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
        }

        var apiAddAttributeReturned = true
        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
                embrace.addSpanProcessor(writingSpanProcessor)
                embrace.addLogRecordProcessor(writingLogProcessor)
                embrace.addLogRecordProcessor(observingLogProcessor)
            },
            testCaseAction = {
                recordSession {
                    val network = findDataSource<NetworkStateDataSource>()
                    clock.tick(5L)
                    network.onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))

                    val span = checkNotNull(embrace.startSpan("guarded-span"))
                    apiAddAttributeReturned = span.addAttribute("emb.app.state.app_key", "spoof")
                    span.addEvent("ev-with-stem", clock.now(), mapOf("emb.app.state.in_event" to "kept"))
                    span.stop()

                    // App logs setting emb.type to native crash or exit are still stamped as normal app logs
                    val appLogger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger("app-logger")
                    appLogger.emit(body = "forged-native-crash") {
                        setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
                        setStringAttribute("emb.app.state.spoof", "bad")
                        setStringAttribute("app.removable", "remove-me")
                    }
                    appLogger.emit(body = "forged-exit") {
                        setStringAttribute(EmbType.System.Exit.key, EmbType.System.Exit.value)
                        setStringAttribute("emb.app.state.spoof", "bad")
                    }
                    // App log using replay event name is NOT swallowed and reaches Embrace
                    appLogger.emit(body = "app-change-event", eventName = StateV2Constants.EVENT_NAME_CHANGE) {
                        setStringAttribute("app.marker", "yes")
                    }
                    // App log with explicit timestamp and spoofed emb.observed_time_unix_nano
                    val pastNs = (clock.now() - 500L).millisToNanos()
                    val customObservedNs = (clock.now() - 250L).millisToNanos()
                    appLogger.emit(
                        body = "app-timed-log",
                        timestamp = pastNs,
                        observedTimestamp = customObservedNs,
                    ) {
                        setStringAttribute(StateV2Constants.ATTR_OBSERVED_TIME_UNIX_NANO, "999")
                    }
                }
            },
            assertAction = {
                assertFalse(apiAddAttributeReturned)
                val session = getSingleSessionEnvelope()
                val sessionSpan = checkNotNull(session.getSessionPartSpan())
                assertNull(sessionSpan.attributes?.findAttributeValue("emb.private.applied_limit.span_attribute.drop"))

                val guardedSpan = session.data.spans.orEmpty().single { it.name == "guarded-span" }
                val guardedAttrs = guardedSpan.attributes.orEmpty().associate { it.key to it.data }
                assertEquals("ok", guardedAttrs["allowed.start"])
                assertEquals("ok", guardedAttrs["allowed.ending"])
                assertFalse(guardedAttrs.keys.any { it != null && it.startsWith("emb.app.state.start_") })
                assertFalse(guardedAttrs.keys.any { it != null && it.startsWith("emb.app.state.ending_") })
                assertNull(guardedAttrs["emb.app.state.app_key"])
                // Span events allow emb.app.state.* keys
                val ev = guardedSpan.events.orEmpty().single { it.name == "ev-with-stem" }
                assertEquals("kept", ev.attributes?.findAttributeValue("emb.app.state.in_event"))

                // Forged native crash and exit logs from app get current process's state stamp, spoof stripped
                val embraceLogs = getLogEnvelopes(1, logsOrderedByTimestamp = false).flatMap { it.data.logs.orEmpty() }
                val forgedCrash = embraceLogs.single { it.body == "forged-native-crash" }
                assertTrue(
                    checkNotNull(forgedCrash.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                        .contains("network=wifi"),
                )
                assertNull(forgedCrash.attributes?.findAttributeValue("emb.app.state.spoof"))

                val forgedExit = embraceLogs.single { it.body == "forged-exit" }
                assertTrue(
                    checkNotNull(forgedExit.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                        .contains("network=wifi"),
                )
                assertNull(forgedExit.attributes?.findAttributeValue("emb.app.state.spoof"))

                // Downstream log processor sees allowed writes/removals while all 10 setters & removeAttribute under stem were refused
                val downstreamCrash = downstreamLogRecords.single { it.body == "forged-native-crash" }
                assertEquals("ok", downstreamCrash.attributes["allowed.logproc"])
                assertNull(downstreamCrash.attributes["app.removable"])
                assertEquals("wifi", downstreamCrash.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertNotEquals(999_999L, downstreamCrash.attributes[StateV2Constants.ATTR_SEQ])
                assertNotNull(downstreamCrash.attributes[StateV2Constants.ATTR_SEQ])
                assertFalse(downstreamCrash.attributes.keys.any { it.startsWith("emb.app.state.logproc_") })
                assertNull(downstreamCrash.attributes["emb.app.state.spoof"])

                // Replay events also refuse writes/removals under emb.app.state. from app log processors
                val downstreamReplay = downstreamLogRecords.last {
                    it.eventName == StateV2Constants.EVENT_NAME_CHANGE &&
                        it.attributes[StateV2Constants.ATTR_NAME] == "network"
                }
                assertEquals("ok", downstreamReplay.attributes["allowed.logproc"])
                assertEquals("wifi", downstreamReplay.attributes[StateV2Constants.ATTR_NEW_VALUE])
                assertNotEquals(999_999L, downstreamReplay.attributes[StateV2Constants.ATTR_SEQ])
                assertFalse(downstreamReplay.attributes.keys.any { it.startsWith("emb.app.state.logproc_") })

                val customerForgedCrash = logExporter.exportedLogs.single { it.body == "forged-native-crash" }
                assertEquals("wifi", customerForgedCrash.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertNull(customerForgedCrash.attributes["emb.app.state.spoof"])
                assertFalse(customerForgedCrash.attributes.keys.any { it.startsWith("emb.app.state.logproc_") })

                val customerForgedExit = logExporter.exportedLogs.single { it.body == "forged-exit" }
                assertEquals("wifi", customerForgedExit.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertNull(customerForgedExit.attributes["emb.app.state.spoof"])

                // App log with event name emb.app.state.change reached Embrace
                val appChangeLog = embraceLogs.single { it.body == "app-change-event" }
                assertEquals("yes", appChangeLog.attributes?.findAttributeValue("app.marker"))

                // App timed log: Embrace copy gets SDK observed time (not "999"), customer exporter keeps "999" and custom observedTimestamp
                val embraceTimed = embraceLogs.single { it.body == "app-timed-log" }
                val observedOnEmbrace = checkNotNull(
                    embraceTimed.attributes?.findAttributeValue(StateV2Constants.ATTR_OBSERVED_TIME_UNIX_NANO),
                )
                assertNotEquals("999", observedOnEmbrace)
                val customerTimed = logExporter.exportedLogs.single { it.body == "app-timed-log" }
                assertEquals("999", customerTimed.attributes[StateV2Constants.ATTR_OBSERVED_TIME_UNIX_NANO])
            },
        )
    }

    @Test
    fun `held journal write does not delay stamps or links while replay waits and drops past 1000 waiting changes`() {
        val logExporter = FakeLogRecordExporter()
        val seenLogRecordsByProcessor = mutableListOf<ReadWriteLogRecord>()
        val seenEndedSpansByProcessor = mutableListOf<SpanData>()
        val logProcessor = object : LogRecordProcessor {
            override fun onEmit(log: ReadWriteLogRecord, context: Context) {
                seenLogRecordsByProcessor.add(log)
            }

            override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
            override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
        }
        val spanProcessor = object : SpanProcessor {
            override fun onStart(span: ReadWriteSpan, parentContext: Context) {}
            override fun onEnding(span: ReadWriteSpan) {}
            override fun onEnd(span: ReadableSpan) {
                seenEndedSpansByProcessor.add(span.toSpanData())
            }

            override fun isStartRequired(): Boolean = false
            override fun isEndRequired(): Boolean = true
            override fun isOnEndingRequired(): Boolean = false
            override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
            override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
        }

        var immediateStampHadNewValue = false
        var immediateLogSeq = -1L
        var immediateSpanSeq = -1L
        var replayEventsBeforeWrite = -1
        var replayEventsWhilePartStillOpen = -1

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addLogRecordProcessor(logProcessor)
                embrace.addSpanProcessor(spanProcessor)
            },
            testCaseAction = {
                val args = findDataSource<TestStateDataSource>().instrumentationArgs
                val burstSource = checkNotNull(
                    testRule.services.instrumentationRegistry.add { ReplayBurstStateDataSource(args) },
                )

                val persistenceExec = setupInterface.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)

                recordSession {
                    // Hold journal writes back
                    persistenceExec.blockingMode = true

                    clock.tick(10L)
                    burstSource.onStateChange("held-value", clock.now())
                    embrace.logMessage("log-while-write-held", Severity.INFO)
                    val span = checkNotNull(embrace.startSpan("span-while-write-held"))
                    span.stop()

                    val logRecord = seenLogRecordsByProcessor.single { it.body == "log-while-write-held" }
                    immediateStampHadNewValue = logRecord.attributes["${StateV2Constants.PREFIX_VALUE}replay-burst"] == "held-value"
                    immediateLogSeq = logRecord.attributes[StateV2Constants.ATTR_SEQ] as? Long ?: -1L
                    val endedSpanWhileHeld = seenEndedSpansByProcessor.single { it.name == "span-while-write-held" }
                    immediateSpanSeq = endedSpanWhileHeld.attributes[StateV2Constants.ATTR_SEQ] as? Long ?: -1L
                    replayEventsBeforeWrite = seenLogRecordsByProcessor.count {
                        it.eventName == StateV2Constants.EVENT_NAME_CHANGE &&
                            it.attributes[StateV2Constants.ATTR_NEW_VALUE] == "held-value"
                    }

                    // Release persistence worker -> change event arrives while part is still in progress
                    persistenceExec.blockingMode = false
                    persistenceExec.runCurrentlyBlocked()
                    replayEventsWhilePartStillOpen = seenLogRecordsByProcessor.count {
                        it.eventName == StateV2Constants.EVENT_NAME_CHANGE &&
                            it.attributes[StateV2Constants.ATTR_NEW_VALUE] == "held-value"
                    }

                    // Now hold persistence worker again and queue > 1,000 changes to exceed 1,000 waiting limit
                    persistenceExec.blockingMode = true
                    repeat(1020) { i ->
                        burstSource.onStateChange("overflow-$i", clock.now())
                    }
                    persistenceExec.blockingMode = false
                    persistenceExec.runCurrentlyBlocked()
                }
            },
            assertAction = {
                val env = getSingleSessionEnvelope()
                val changeLog = env.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                val heldEventSeq = checkNotNull(
                    changeLog.events.orEmpty().single {
                        it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "held-value"
                    }.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ),
                ).toLong()
                val storedHeldSpan = env.data.spans.orEmpty().single { it.name == "span-while-write-held" }
                val storedSpanSeq = checkNotNull(storedHeldSpan.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ)).toLong()

                assertTrue("Stamp must reflect change before disk write", immediateStampHadNewValue)
                assertEquals("Log seq must equal held change seq before disk write", heldEventSeq, immediateLogSeq)
                assertEquals("Span seq must equal held change seq before disk write", heldEventSeq, immediateSpanSeq)
                assertEquals("Stored span seq must equal held change seq", heldEventSeq, storedSpanSeq)
                assertEquals("Replay event must wait for disk write", 0, replayEventsBeforeWrite)
                assertEquals("Replay event must arrive while part is open", 1, replayEventsWhilePartStillOpen)

                val sessionSpan = checkNotNull(env.getSessionPartSpan())
                val droppedEvents = sessionSpan.attributes?.findAttributeValue("emb.private.applied_limit.state_change_event.drop")
                    ?.toInt()
                assertNotNull("Expected state_change_event drops to be counted", droppedEvents)
                assertTrue("Expected at least 20 dropped change events, got $droppedEvents", checkNotNull(droppedEvents) >= 20)
            },
        )
    }

    @Test
    fun `screen transitions carry outgoing frame counts for native and hosted screens and not system placeholders`() {
        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            testCaseAction = {
                recordSession {
                    val nav = findDataSource<io.embrace.android.embracesdk.internal.instrumentation.navigation.NavigationStateDataSource>()
                    val args = findDataSource<TestStateDataSource>().instrumentationArgs
                    var dropCount = 3
                    var expectedCount = 60
                    args.navigationTrackingService.addScreenAttributesSource { sink ->
                        sink(
                            io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES,
                            dropCount.toString(),
                        )
                        sink(
                            io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES,
                            expectedCount.toString(),
                        )
                    }

                    // Transition to system placeholder Backgrounded first, then leave it -> no frame counts attached
                    clock.tick(5L)
                    nav.onStateChange(SchemaType.NavigationState.Screen.Backgrounded, clock.now())
                    clock.tick(10L)
                    nav.onStateChange(SchemaType.NavigationState.Screen.Named("HomeActivity"), clock.now())

                    // Leaving HomeActivity for HostedCheckout -> carries 3 / 60
                    clock.tick(10L)
                    io.embrace.android.embracesdk.internal.EmbraceInternalApi.internalInterface
                        .reportState("screen-automatic", "HostedCheckout", clock.now())

                    // Leaving HostedCheckout for ProfileActivity -> carries SDK frame counts accrued while HostedCheckout showed
                    dropCount = 7
                    expectedCount = 120
                    clock.tick(10L)
                    nav.onStateChange(SchemaType.NavigationState.Screen.Named("ProfileActivity"), clock.now())

                    // Direct part-to-part transition via endUserSession() leaves no not_in_session_count
                    embrace.endUserSession()
                }
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2, io.embrace.android.embracesdk.internal.arch.state.ProcessState.FOREGROUND, assertOrdering = false)
                val part1 = sessions.single { env ->
                    val cl = env.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                    cl.events.orEmpty().any { it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "ProfileActivity" }
                }
                val part2 = sessions.single { it !== part1 }

                val cl1 = part1.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                val toHome = cl1.events.orEmpty().single {
                    it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "HomeActivity"
                }
                assertNull(toHome.attributes?.findAttributeValue("smoothness.dropped_frames"))

                val toHosted = cl1.events.orEmpty().single {
                    it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "HostedCheckout"
                }
                assertEquals("3", toHosted.attributes?.findAttributeValue("smoothness.dropped_frames"))
                assertEquals("60", toHosted.attributes?.findAttributeValue("smoothness.expected_frames"))

                val toProfile = cl1.events.orEmpty().single {
                    it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "ProfileActivity"
                }
                assertEquals("7", toProfile.attributes?.findAttributeValue("smoothness.dropped_frames"))
                assertEquals("120", toProfile.attributes?.findAttributeValue("smoothness.expected_frames"))

                // Direct endSession() rotation produces zero not_in_session_count on part2
                val cl2 = part2.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                assertTrue(
                    cl2.attributes.orEmpty().none { it.key?.startsWith(StateV2Constants.PREFIX_NOT_IN_SESSION_COUNT) == true },
                )
            },
        )
    }

    @Test
    fun `throwing native crash send does not leak dead state onto subsequent logs of current process`() {
        var sawCurrentNetworkOnSecondLog = false
        val throwingOnceProcessor = object : LogRecordProcessor {
            override fun onEmit(log: ReadWriteLogRecord, context: Context) {
                if (log.attributes[EmbType.System.NativeCrash.key] == EmbType.System.NativeCrash.value) {
                    error("simulated crash log processor failure")
                }
                if (log.body == "live-after-throwing-crash") {
                    sawCurrentNetworkOnSecondLog = log.attributes["${StateV2Constants.PREFIX_VALUE}network"] == "wifi"
                }
            }

            override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
            override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
        }
        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            setupAction = {
                getFakeErrorHandler().throwOnSdkError = false
            },
            preSdkStartAction = {
                embrace.addLogRecordProcessor(throwingOnceProcessor)
            },
            testCaseAction = {
                recordSession {
                    findDataSource<NetworkStateDataSource>().onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))
                    val args = findDataSource<TestStateDataSource>().instrumentationArgs
                    val deadStamp = io.embrace.android.embracesdk.internal.state.DeadProcessStateStamp(
                        seq = 99L,
                        entries = listOf(io.embrace.android.embracesdk.internal.state.StateEntry("network", "none", false)),
                        staleStates = emptySet(),
                    )
                    runCatching {
                        args.destination.addLog(
                            schemaType = SchemaType.NativeCrash(
                                io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes(),
                            ),
                            severity = io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity.ERROR,
                            message = "",
                            timestampMs = clock.now(),
                            deadProcessState = deadStamp,
                        )
                    }
                    embrace.logMessage("live-after-throwing-crash", Severity.INFO)
                }
            },
            assertAction = {
                assertTrue(sawCurrentNetworkOnSecondLog)
                val liveLogs = getLogEnvelopes(2, logsOrderedByTimestamp = false).flatMap { it.data.logs.orEmpty() }
                val afterCrash = liveLogs.single { it.body == "live-after-throwing-crash" }
                assertTrue(
                    checkNotNull(afterCrash.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                        .contains("network=wifi"),
                )
            },
        )
    }

    private fun attemptAllTenSetters(
        mutator: io.opentelemetry.kotlin.attributes.AttributesMutator,
        prefix: String,
    ) {
        mutator.setBooleanAttribute("${prefix}bool", true)
        mutator.setStringAttribute("${prefix}str", "bad")
        mutator.setLongAttribute("${prefix}long", 1L)
        mutator.setDoubleAttribute("${prefix}double", 1.5)
        mutator.setBooleanListAttribute("${prefix}blist", listOf(true))
        mutator.setStringListAttribute("${prefix}slist", listOf("bad"))
        mutator.setLongListAttribute("${prefix}llist", listOf(1L))
        mutator.setDoubleListAttribute("${prefix}dlist", listOf(1.5))
        mutator.setByteArrayAttribute("${prefix}bytes", byteArrayOf(1, 2))
        mutator.setAnyValueAttribute("${prefix}any", AnyValue.StringValue("bad"))
    }

    private class ReplayBurstState(value: String) : SchemaType.State<String>(value, "replay-burst")
    private class ReplayBurstStateDataSource(args: InstrumentationArgs) : StateDataSource<String>(
        args = args,
        stateTypeFactory = ::ReplayBurstState,
        defaultValue = "init",
        maxTransitions = 2000,
    )
}
