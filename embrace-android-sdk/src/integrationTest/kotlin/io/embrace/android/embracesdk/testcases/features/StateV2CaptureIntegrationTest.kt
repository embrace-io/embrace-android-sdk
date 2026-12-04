@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.instrumentation.navigation.NavigationStateDataSource
import io.embrace.android.embracesdk.internal.instrumentation.network.NetworkStateDataSource
import io.embrace.android.embracesdk.internal.instrumentation.powersave.LowPowerDataSource
import io.embrace.android.embracesdk.internal.instrumentation.powersave.PowerStateDataSource
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.state.StateBusKeys
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateV2Constants
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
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
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
internal class StateV2CaptureIntegrationTest {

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
        }
    }

    private val v2RemoteConfig = RemoteConfig(
        pctStateCaptureEnabledV2 = 100f,
        pctStateV2Enabled = 100f,
        pctMultiFilePersistenceEnabled = 100f,
    )

    @Test
    fun `change log span carries deterministic sha256 ids and agrees with log stamps and spans across parts`() {
        val logExporter = FakeLogRecordExporter()
        val spanExporter = FakeSpanExporter()
        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            preSdkStartAction = {
                embrace.setResourceAttribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, "app-spoofed")
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    val network = findDataSource<NetworkStateDataSource>()
                    val nav = findDataSource<NavigationStateDataSource>()

                    // Initial values exist as soon as data sources start (including eager power=normal)
                    embrace.logMessage("initial-log", Severity.INFO)

                    clock.tick(10L)
                    network.onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(isConnected = true))
                    embrace.logMessage("after-wifi", Severity.INFO)

                    clock.tick(10L)
                    val span = checkNotNull(embrace.startSpan("work-during-change"))
                    clock.tick(1L)
                    nav.onStateChange(SchemaType.NavigationState.Screen.Named("CartActivity"), clock.now())
                    embrace.logMessage("after-cart", Severity.INFO)
                    val betweenSpan = checkNotNull(embrace.startSpan("between-two-changes"))
                    betweenSpan.stop()
                    clock.tick(1L)
                    network.onNetworkConnectivityStatusChanged(ConnectivityStatus.None)
                    span.stop()
                }
                // Log while backgrounded (system placeholder screen-automatic~Backgrounded)
                embrace.logMessage("while-backgrounded", Severity.INFO)
                // Second part opens with latest values from first part
                recordSession {
                    embrace.logMessage("part-two-log", Severity.INFO)
                }
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2, state = ProcessState.FOREGROUND, assertOrdering = false)
                val part1 = sessions.single { env -> env.data.spans.orEmpty().any { it.name == "work-during-change" } }
                val part2 = sessions.single { it !== part1 }

                // Change log span properties & exact SHA-256 derived traceId/spanId
                val part1Spans = part1.data.spans.orEmpty()
                val changeLog1 = part1Spans.last()
                assertEquals(StateV2Constants.CHANGE_LOG_SPAN_NAME, changeLog1.name)
                assertEquals(1, part1.findSpansOfType(EmbType.State).size)
                assertNull(changeLog1.links)
                assertEquals("0000000000000000", changeLog1.parentSpanId)
                assertEquals(Span.Status.UNSET, changeLog1.status)
                assertEquals(PrivateSpan.value, changeLog1.attributes?.findAttributeValue(PrivateSpan.key))

                val part1Id = part1.getSessionPartId()
                val digest = MessageDigest.getInstance("SHA-256").digest("states:$part1Id".toByteArray(Charsets.UTF_8))
                val expectedTraceId = digest.copyOfRange(0, 16).joinToString("") { "%02x".format(it) }
                val expectedSpanId = digest.copyOfRange(16, 24).joinToString("") { "%02x".format(it) }
                assertEquals(expectedTraceId, changeLog1.traceId)
                assertEquals(expectedSpanId, changeLog1.spanId)

                // Verify emb-states never reaches external span exporter
                assertFalse(spanExporter.exportedSpans.any { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME })

                // Verify Resource emb.process_identifier kept SDK's own value over app's spoof
                val realProcessId = checkNotNull(
                    part1.getSessionPartSpan()?.attributes?.findAttributeValue(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER),
                )
                assertNotEquals("app-spoofed", realProcessId)
                assertEquals(
                    realProcessId,
                    logExporter.exportedLogs.first().resource.attributes[EmbSessionAttributes.EMB_PROCESS_IDENTIFIER],
                )

                // Verify Embrace log payloads carry initial eager values (network, power=normal, screen)
                val embraceLogs = getLogEnvelopes(2, logsOrderedByTimestamp = false).flatMap { it.data.logs.orEmpty() }
                val initialLog = embraceLogs.single { it.body == "initial-log" }
                val initialPacked = checkNotNull(initialLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                val initialParsed = parsePacked(initialPacked)
                assertEquals("normal" to false, initialParsed["power"])
                assertNotNull(initialParsed["network"])
                assertNotNull(initialParsed["screen-automatic"])

                // Two changes 1 ms apart get distinct consecutive seqs; log and span between them carry first change's seq
                val cartEvent = changeLog1.events.orEmpty().single {
                    it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "CartActivity"
                }
                val cartEventSeq = checkNotNull(cartEvent.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ)).toLong()
                val noneEvent = changeLog1.events.orEmpty().single {
                    it.name == "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}network" &&
                        it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "none"
                }
                val noneEventSeq = checkNotNull(noneEvent.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ)).toLong()
                assertEquals(cartEventSeq + 1L, noneEventSeq)

                val betweenSpan = part1Spans.single { it.name == "between-two-changes" }
                assertEquals(cartEventSeq.toString(), betweenSpan.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ))
                assertNull(betweenSpan.attributes?.findAttributeValue(StateV2Constants.ATTR_END_SEQ))

                // Verify work span link resolves against change log to exact start, end, and intermediate changes
                val workSpan = part1Spans.single { it.name == "work-during-change" }
                val workStartSeq = checkNotNull(workSpan.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ)).toLong()
                val workEndSeq = checkNotNull(workSpan.attributes?.findAttributeValue(StateV2Constants.ATTR_END_SEQ)).toLong()
                assertEquals(noneEventSeq, workEndSeq)
                assertTrue(workStartSeq < cartEventSeq)
                val replayedAtStart = replayChangeLog(changeLog1, workStartSeq)
                assertEquals("wifi" to false, replayedAtStart["network"])
                assertEquals("normal" to false, replayedAtStart["power"])
                val replayedAtEnd = replayChangeLog(changeLog1, workEndSeq)
                assertEquals("none" to false, replayedAtEnd["network"])
                assertEquals("CartActivity" to false, replayedAtEnd["screen-automatic"])
                val changesDuringWork = changeLog1.events.orEmpty().filter { ev ->
                    val s = ev.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ)?.toLong() ?: -1L
                    s in (workStartSeq + 1L)..workEndSeq
                }.map { it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) }
                assertEquals(listOf("CartActivity", "none"), changesDuringWork)

                // Verify Embrace log payloads carry packed stamp & seq, no v1 emb.state.<name>, and agree with replay
                val afterCartLog = embraceLogs.single { it.body == "after-cart" }
                val cartSeq = checkNotNull(afterCartLog.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ)).toLong()
                assertEquals(cartEventSeq, cartSeq)
                val cartPacked = checkNotNull(afterCartLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                assertTrue(cartPacked.contains("network=wifi"))
                assertTrue(cartPacked.contains("power=normal"))
                assertTrue(cartPacked.contains("screen-automatic=CartActivity"))
                assertNull(afterCartLog.attributes?.findAttributeValue("emb.state.network"))
                assertNotNull(afterCartLog.attributes?.findAttributeValue(EmbSessionAttributes.EMB_STATE))

                // Replaying part1's change log to cartSeq produces the exact values on after-cart
                val replayed = replayChangeLog(changeLog1, cartSeq)
                assertEquals("wifi", replayed["network"]?.first)
                assertEquals("normal", replayed["power"]?.first)
                assertEquals("CartActivity", replayed["screen-automatic"]?.first)

                // Placeholder screen event carries new_value_type=system, and part-two log carries ~ in packed & system on customer log
                val bgEvent = changeLog1.events.orEmpty().last {
                    it.name == "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}screen-automatic" &&
                        it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "Backgrounded"
                }
                assertEquals(
                    StateV2Constants.VALUE_TYPE_SYSTEM,
                    bgEvent.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE_TYPE),
                )
                assertNull(noneEvent.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE_TYPE))

                val bgLog = embraceLogs.single { it.body == "while-backgrounded" }
                val bgPacked = checkNotNull(bgLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                assertTrue("Expected screen-automatic~Backgrounded in $bgPacked", bgPacked.contains("screen-automatic~Backgrounded"))

                // Part 2 opens with latest values from Part 1 (including network=none and screen=Backgrounded)
                val changeLog2 = part2.data.spans.orEmpty().last()
                assertEquals(StateV2Constants.CHANGE_LOG_SPAN_NAME, changeLog2.name)
                assertEquals("none", changeLog2.attributes?.findAttributeValue("${StateV2Constants.PREFIX_INITIAL_VALUE}network"))
                assertEquals(
                    "Backgrounded",
                    changeLog2.attributes?.findAttributeValue("${StateV2Constants.PREFIX_INITIAL_VALUE}screen-automatic"),
                )
                assertEquals(
                    StateV2Constants.VALUE_TYPE_SYSTEM,
                    changeLog2.attributes?.findAttributeValue("${StateV2Constants.PREFIX_INITIAL_VALUE_TYPE}screen-automatic"),
                )

                // Customer log exporter sees plain attributes for every state, system value type on screen placeholder only, and never packed
                assertTrue(logExporter.exportedLogs.none { it.attributes.containsKey(StateV2Constants.ATTR_PACKED) })
                val customerAfterCart = logExporter.exportedLogs.single { it.body == "after-cart" }
                assertEquals("wifi", customerAfterCart.attributes["${StateV2Constants.PREFIX_VALUE}network"])
                assertEquals("normal", customerAfterCart.attributes["${StateV2Constants.PREFIX_VALUE}power"])
                assertEquals("CartActivity", customerAfterCart.attributes["${StateV2Constants.PREFIX_VALUE}screen-automatic"])
                assertNull(customerAfterCart.attributes["${StateV2Constants.PREFIX_VALUE_TYPE}network"])
                assertNull(customerAfterCart.attributes["${StateV2Constants.PREFIX_VALUE_TYPE}screen-automatic"])
                assertEquals(cartSeq, customerAfterCart.attributes[StateV2Constants.ATTR_SEQ])

                val customerBgLog = logExporter.exportedLogs.single { it.body == "while-backgrounded" }
                assertEquals("Backgrounded", customerBgLog.attributes["${StateV2Constants.PREFIX_VALUE}screen-automatic"])
                assertEquals(
                    StateV2Constants.VALUE_TYPE_SYSTEM,
                    customerBgLog.attributes["${StateV2Constants.PREFIX_VALUE_TYPE}screen-automatic"],
                )

                // Association change events match change-log events 1-to-1 and carry no full-state value.<name> attributes
                val expectedReplayTriples = (changeLog1.events.orEmpty() + changeLog2.events.orEmpty()).map { ev ->
                    Triple(
                        ev.name.orEmpty().removePrefix(StateV2Constants.CHANGE_LOG_EVENT_PREFIX),
                        checkNotNull(ev.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ)).toLong(),
                        ev.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE),
                    )
                }
                val exportedChangeEvents = logExporter.exportedLogs.filter { it.eventName == StateV2Constants.EVENT_NAME_CHANGE }
                val actualReplayTriples = exportedChangeEvents.map { ev ->
                    Triple(
                        ev.attributes[StateV2Constants.ATTR_NAME] as String,
                        ev.attributes[StateV2Constants.ATTR_SEQ] as Long,
                        ev.attributes[StateV2Constants.ATTR_NEW_VALUE] as String?,
                    )
                }
                assertEquals(expectedReplayTriples, actualReplayTriples)
                assertTrue(
                    exportedChangeEvents.all { ev ->
                        ev.attributes.keys.none { it.startsWith(StateV2Constants.PREFIX_VALUE) }
                    },
                )
            },
        )
    }

    @Test
    fun `concurrent updates across multiple threads produce one strict sequence and consistent stamps`() {
        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            testCaseAction = {
                recordSession {
                    val network = findDataSource<NetworkStateDataSource>()
                    val power = findDataSource<PowerStateDataSource>()
                    val nav = findDataSource<NavigationStateDataSource>()
                    val testSource = findDataSource<TestStateDataSource>()

                    val startLatch = CountDownLatch(1)
                    val doneLatch = CountDownLatch(5)
                    val threads = listOf(
                        Thread {
                            startLatch.await()
                            repeat(25) { i ->
                                val status = if (i % 2 == 0) ConnectivityStatus.Wifi(true) else ConnectivityStatus.None
                                network.onNetworkConnectivityStatusChanged(status)
                            }
                            doneLatch.countDown()
                        },
                        Thread {
                            startLatch.await()
                            repeat(25) { i ->
                                val mode = if (i % 2 == 0) {
                                    SchemaType.PowerState.PowerMode.LOW
                                } else {
                                    SchemaType.PowerState.PowerMode.NORMAL
                                }
                                power.onStateChange(mode, clock.now())
                            }
                            doneLatch.countDown()
                        },
                        Thread {
                            startLatch.await()
                            repeat(25) { i ->
                                nav.onStateChange(SchemaType.NavigationState.Screen.Named("Screen$i"), clock.now())
                            }
                            doneLatch.countDown()
                        },
                        Thread {
                            startLatch.await()
                            repeat(25) { i ->
                                testSource.onStateChange("val-$i", clock.now())
                            }
                            doneLatch.countDown()
                        },
                        Thread {
                            startLatch.await()
                            repeat(20) { i ->
                                embrace.logMessage("concurrent-log-$i", Severity.INFO)
                            }
                            doneLatch.countDown()
                        },
                    )
                    threads.forEach(Thread::start)
                    startLatch.countDown()
                    assertTrue(doneLatch.await(15, TimeUnit.SECONDS))
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val changeLog = session.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                val events = changeLog.events.orEmpty()
                assertTrue(events.size >= 100)

                val seqs = events.map { checkNotNull(it.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ)).toLong() }
                // Strictly increasing, unique sequence numbers
                for (i in 1 until seqs.size) {
                    assertTrue("Expected ${seqs[i]} > ${seqs[i - 1]}", seqs[i] > seqs[i - 1])
                }
                assertEquals(seqs.size, seqs.toSet().size)

                // Every concurrent log's packed stamp agrees with replaying the change log to its seq
                val logs = getLogEnvelopes(1, logsOrderedByTimestamp = false).flatMap { it.data.logs.orEmpty() }
                assertEquals(20, logs.size)
                for (log in logs) {
                    val seq = checkNotNull(log.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ)).toLong()
                    val packed = checkNotNull(log.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                    val parsed = parsePacked(packed)
                    val replayed = replayChangeLog(changeLog, seq)
                    assertEquals(replayed.keys, parsed.keys)
                    for ((k, expected) in replayed) {
                        assertEquals("Mismatch for $k at seq $seq", expected, parsed[k])
                    }
                }
            },
        )
    }

    @Test
    fun `part opening before states and changes with no session part chain accurately`() {
        val logExporter = FakeLogRecordExporter()
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = false),
            ),
            persistedRemoteConfig = v2RemoteConfig,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
            },
            testCaseAction = {
                // Changes before Part 1 (background with bg capture off -> no session part open)
                val testSource = findDataSource<TestStateDataSource>()
                clock.tick(10L)
                testSource.onStateChange("between-0-a", clock.now())
                clock.tick(10L)
                testSource.onStateChange("between-0-b", clock.now())

                // Part 1
                recordSession {
                    clock.tick(10L)
                    testSource.onStateChange("in-part-1", clock.now())
                }

                // Changes between Part 1 and Part 2 (no session part open)
                clock.tick(10L)
                testSource.onStateChange("between-1-a", clock.now())
                clock.tick(10L)
                testSource.onStateChange("between-1-b", clock.now())
                clock.tick(10L)
                testSource.onStateChange("between-1-c", clock.now())

                // Part 2
                recordSession {
                    clock.tick(10L)
                    testSource.onStateChange("in-part-2", clock.now())
                }

                // Changes after last session part are not kept in any count or change log
                clock.tick(10L)
                testSource.onStateChange("after-last-part", clock.now())
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2, state = ProcessState.FOREGROUND, assertOrdering = false)
                val part1 = sessions.single { env ->
                    env.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                        .events.orEmpty().any { it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "in-part-1" }
                }
                val part2 = sessions.single { it !== part1 }

                val cl1 = part1.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                val cl2 = part2.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }

                assertEquals(
                    "between-0-b",
                    cl1.attributes?.findAttributeValue("${StateV2Constants.PREFIX_INITIAL_VALUE}test"),
                )
                // Initial value ("UNKNOWN") + 2 changes = 3 changes of "test" before Part 1 opened
                assertEquals(
                    "3",
                    cl1.attributes?.findAttributeValue("${StateV2Constants.PREFIX_NOT_IN_SESSION_COUNT}test"),
                )

                // Between Part 1 and Part 2: 3 changes of "test"
                assertEquals(
                    "between-1-c",
                    cl2.attributes?.findAttributeValue("${StateV2Constants.PREFIX_INITIAL_VALUE}test"),
                )
                assertEquals(
                    "3",
                    cl2.attributes?.findAttributeValue("${StateV2Constants.PREFIX_NOT_IN_SESSION_COUNT}test"),
                )

                // Chaining check: Part2.initial_seq - sum(not_in_session_count) == Part1 close seq, and initial_seq >= last between change
                val cl1Initial = checkNotNull(cl1.attributes?.findAttributeValue(StateV2Constants.ATTR_INITIAL_SEQ)).toLong()
                val cl1Dropped = cl1.attributes?.findAttributeValue(StateV2Constants.ATTR_DROPPED_CHANGES)?.toLong() ?: 0L
                val cl1CloseSeq = cl1Initial + cl1.events.orEmpty().size + cl1Dropped

                val cl2Initial = checkNotNull(cl2.attributes?.findAttributeValue(StateV2Constants.ATTR_INITIAL_SEQ)).toLong()
                val cl2NotInSessionSum = cl2.attributes.orEmpty()
                    .filter { it.key?.startsWith(StateV2Constants.PREFIX_NOT_IN_SESSION_COUNT) == true }
                    .sumOf { it.data?.toLong() ?: 0L }
                assertEquals(cl1CloseSeq, cl2Initial - cl2NotInSessionSum)
                assertTrue(cl2Initial >= cl1CloseSeq + 3L)

                // Neither change log nor customer change events contain between-part or after-last-part changes
                val allChangeLogValues = (cl1.events.orEmpty() + cl2.events.orEmpty())
                    .mapNotNull { it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) }
                for (omitted in listOf("between-1-a", "between-1-b", "between-1-c", "after-last-part")) {
                    assertFalse("Expected $omitted absent from change logs", allChangeLogValues.contains(omitted))
                }
                val exportedChangeValues = logExporter.exportedLogs
                    .filter { it.eventName == StateV2Constants.EVENT_NAME_CHANGE }
                    .mapNotNull { it.attributes[StateV2Constants.ATTR_NEW_VALUE] }
                assertFalse(exportedChangeValues.contains("between-1-a"))
                assertFalse(exportedChangeValues.contains("after-last-part"))
            },
        )
    }

    @Test
    fun `background activity enabled part opens at zero with no initial values and lists first values`() {
        val logExporter = FakeLogRecordExporter()
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = true),
            ),
            persistedRemoteConfig = v2RemoteConfig,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
            },
            testCaseAction = {
                recordSession(isBackgroundActivityEnabled = true) {}
            },
            assertAction = {
                val bgPart = getSessionEnvelopes(1, state = ProcessState.BACKGROUND).single()
                val bgChangeLog = bgPart.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                assertEquals("0", bgChangeLog.attributes?.findAttributeValue(StateV2Constants.ATTR_INITIAL_SEQ))
                assertTrue(
                    bgChangeLog.attributes.orEmpty().none { it.key?.startsWith(StateV2Constants.PREFIX_INITIAL_VALUE) == true },
                )
                val networkFirst = bgChangeLog.events.orEmpty().first { it.name == "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}network" }
                assertEquals("unknown", networkFirst.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE))
                assertNull(networkFirst.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE_TYPE))

                val powerEvents = bgChangeLog.events.orEmpty().filter { it.name == "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}power" }
                assertEquals("unknown", powerEvents.first().attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE))
                assertNull(powerEvents.first().attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE_TYPE))
                assertEquals("normal", powerEvents.last().attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE))
                assertNull(powerEvents.last().attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE_TYPE))

                val screenFirst = bgChangeLog.events.orEmpty().first {
                    it.name == "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}screen-automatic"
                }
                assertEquals("Initializing", screenFirst.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE))
                assertEquals(
                    StateV2Constants.VALUE_TYPE_SYSTEM,
                    screenFirst.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE_TYPE),
                )

                // Background part's own span started before any state had a value -> no start seq, has end_seq
                val bgSessionSpan = checkNotNull(bgPart.getSessionPartSpan())
                assertNull(bgSessionSpan.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ))
                val bgEndSeq = checkNotNull(bgSessionSpan.attributes?.findAttributeValue(StateV2Constants.ATTR_END_SEQ)).toLong()
                assertTrue(bgEndSeq > 0L)

                // No snapshot event was emitted for the background part that opened at 0; only the later foreground part emits one
                val snapshots = logExporter.exportedLogs.filter { it.eventName == StateV2Constants.EVENT_NAME_SNAPSHOT }
                assertTrue(snapshots.none { it.attributes[StateV2Constants.ATTR_SEQ] == 0L })
                assertTrue(snapshots.all { (it.attributes[StateV2Constants.ATTR_SEQ] as? Long ?: 0L) >= bgEndSeq })
            },
        )
    }

    @Test
    fun `limits instrumentation drops timestamps hosted reports and attributes follow capture rules`() {
        val logExporter = FakeLogRecordExporter()
        var pastValidMs = 0L
        var hostedScreenMs = 0L
        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
            },
            testCaseAction = {
                val args = findDataSource<TestStateDataSource>().instrumentationArgs
                val highLimitState = checkNotNull(
                    testRule.services.instrumentationRegistry.add { HighLimitTestStateDataSource(args) },
                )
                val attrState = checkNotNull(
                    testRule.services.instrumentationRegistry.add { AttributeTestStateDataSource(args) },
                )
                val emptyFirstState = checkNotNull(
                    testRule.services.instrumentationRegistry.add { EmptyFirstValueTestStateDataSource(args) },
                )
                val hostedRejectState = checkNotNull(
                    testRule.services.instrumentationRegistry.add { HostedRejectingTestStateDataSource(args) },
                )

                recordSession {
                    val testSource = findDataSource<TestStateDataSource>()
                    val nav = findDataSource<NavigationStateDataSource>()

                    // 1. Out-of-range timestamps refused (before process start and in future), in-range past kept
                    pastValidMs = clock.now()
                    clock.tick(50L)
                    testSource.onStateChange("valid-past", pastValidMs)
                    testSource.onStateChange("too-early", args.processStartTimeMs - 1L)
                    testSource.onStateChange("too-late", clock.now() + 1000L)
                    embrace.logMessage("after-out-of-range", Severity.INFO)

                    // 2. Empty text first value defers declaration until first non-empty in-range report
                    EmbraceInternalApi.internalInterface.reportState("empty-first", "early-hosted", clock.now())
                    emptyFirstState.onStateChange("first-real", clock.now())

                    // 3. Hosted state reporting: valid screen, invalid text on rejecting state, empty value, undeclared, non-hosted state
                    hostedScreenMs = clock.now() - 10L
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "HostedScreen/12345", hostedScreenMs)
                    embrace.logMessage("after-hosted-screen", Severity.INFO)

                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "", clock.now())
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", null, clock.now())
                    EmbraceInternalApi.internalInterface.reportState("hosted-reject", "rejected", clock.now())
                    EmbraceInternalApi.internalInterface.reportState("network", "wifi", clock.now())
                    EmbraceInternalApi.internalInterface.reportState("nonexistent", "x", clock.now())
                    EmbraceInternalApi.internalInterface.reportState(null, "x", clock.now())
                    embrace.logMessage("after-invalid-hosted", Severity.INFO)

                    EmbraceInternalApi.internalInterface.reportState("hosted-reject", "accepted", clock.now())

                    // Undeclared update on event bus adds nothing to any payload
                    val undeclaredDecl = StateDeclaration("undeclared-bus", 100)
                    args.eventBus.emit(StateBusKeys.UPDATE, StateUpdate(undeclaredDecl, "ghost", false, clock.now()))

                    // 4. Instrumentation-reported drops
                    testSource.onStateChange("after-drops", clock.now(), droppedTransitions = 4)

                    // 5. Declared attribute filtering (at most 7 valid keys) & SDK event key override on replay vs change log
                    attrState.onStateChange(
                        newState = "changed",
                        transitionTimeMs = clock.now(),
                        transitionAttributes = mapOf(
                            "custom.ok" to "kept",
                            "emb.type" to "state-supplied-type",
                            "k3" to "v3",
                            "k4" to "v4",
                            "k5" to "v5",
                            "k6" to "v6",
                            "k7" to "v7",
                            "k8" to "dropped-over-seven",
                            "undeclared.key" to "dropped",
                            "emb.app.state.bad" to "dropped",
                            "emb.state.bad" to "dropped",
                        ),
                    )

                    // 6. Per-state limit (100 for test state) + log after limit still carries true latest value
                    repeat(105) { i ->
                        testSource.onStateChange("burst-$i", clock.now())
                    }
                    embrace.logMessage("after-state-limit", Severity.INFO)

                    // 7. Value truncation at 2000 chars and repeat past truncation limit
                    val longA = "x".repeat(2000) + "AAA"
                    val longB = "x".repeat(2000) + "BBB"
                    nav.onStateChange(SchemaType.NavigationState.Screen.Named(longA), clock.now())
                    nav.onStateChange(SchemaType.NavigationState.Screen.Named(longB), clock.now())

                    // Trigger older network status and low power sources so both spans are recorded beside state capture
                    findDataSource<io.embrace.android.embracesdk.internal.instrumentation.network.NetworkStatusDataSource>()
                        .onNetworkConnectivityStatusChanged(ConnectivityStatus.Wifi(true))
                    val lowPower = findDataSource<LowPowerDataSource>()
                    lowPower.onPowerSaveModeChanged(true)
                    clock.tick(10L)
                    lowPower.onPowerSaveModeChanged(false)
                }

                // Second part: hit the 10,000 global limit with a state declared with limit > 10,000
                recordSession {
                    repeat(10_005) { i ->
                        highLimitState.onStateChange("g-$i", clock.now())
                    }
                    embrace.logMessage("after-global-limit", Severity.INFO)
                }
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2, state = ProcessState.FOREGROUND, assertOrdering = false)
                val part1 = sessions.single { env ->
                    val cl = env.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                    cl.attributes?.findAttributeValue(StateV2Constants.ATTR_GLOBAL_CHANGE_LIMIT) == null
                }
                val part2 = sessions.single { it !== part1 }

                val cl1 = part1.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                val part1SessionSpan = checkNotNull(part1.getSessionPartSpan())
                val allLogs = getLogEnvelopes(1, logsOrderedByTimestamp = false).flatMap { it.data.logs.orEmpty() }

                // Per-state limit + instrumentation drops on "test" (1 + 1 + 105 = 107 changes -> 100 listed, 7 refused + 4 drops = 11)
                assertEquals(
                    100,
                    cl1.events.orEmpty().count { it.name == "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}test" },
                )
                assertEquals("100", cl1.attributes?.findAttributeValue("${StateV2Constants.PREFIX_CHANGE_LIMIT}test"))
                assertEquals("11", cl1.attributes?.findAttributeValue("${StateV2Constants.PREFIX_DROPPED_COUNT}test"))
                assertEquals("7", cl1.attributes?.findAttributeValue(StateV2Constants.ATTR_DROPPED_CHANGES))
                assertEquals("burst-104", cl1.attributes?.findAttributeValue("${StateV2Constants.PREFIX_FINAL_VALUE}test"))
                val afterStateLimitLog = allLogs.single { it.body == "after-state-limit" }
                val afterStateLimitSeq = checkNotNull(afterStateLimitLog.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ))
                assertEquals(
                    afterStateLimitSeq,
                    cl1.attributes?.findAttributeValue("${StateV2Constants.PREFIX_FINAL_SEQ}test"),
                )

                // Valid past timestamp kept reporter time; out-of-range timestamps were refused and state kept previous value
                val validPastEvent = cl1.events.orEmpty().single {
                    it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "valid-past"
                }
                assertEquals(pastValidMs.millisToNanos(), validPastEvent.timestampNanos)
                assertTrue(
                    cl1.events.orEmpty().none {
                        val v = it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE)
                        v == "too-early" || v == "too-late"
                    },
                )
                val afterOutOfRangeLog = allLogs.single { it.body == "after-out-of-range" }
                assertTrue(
                    checkNotNull(afterOutOfRangeLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                        .contains("test=valid-past"),
                )
                assertEquals("2", part1SessionSpan.attributes?.findAttributeValue("emb.private.applied_limit.state_change_time.drop"))

                // Hosted screen value with ID accepted as given at supplied time and stamped on next log
                val hostedScreenEvent = cl1.events.orEmpty().single {
                    it.name == "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}screen-automatic" &&
                        it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "HostedScreen/12345"
                }
                assertEquals(hostedScreenMs.millisToNanos(), hostedScreenEvent.timestampNanos)
                assertNull(hostedScreenEvent.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE_TYPE))
                assertNotNull(part1SessionSpan.attributes?.findAttributeValue("emb.usage.report_state"))

                val afterHostedScreenLog = allLogs.single { it.body == "after-hosted-screen" }
                val afterInvalidHostedLog = allLogs.single { it.body == "after-invalid-hosted" }
                assertTrue(
                    checkNotNull(afterHostedScreenLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                        .contains("screen-automatic=HostedScreen/12345"),
                )
                assertEquals(
                    afterHostedScreenLog.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ),
                    afterInvalidHostedLog.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ),
                )
                assertEquals(
                    afterHostedScreenLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED),
                    afterInvalidHostedLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED),
                )

                // Undeclared event-bus update left no trace in payload or external logs
                assertTrue(cl1.events.orEmpty().none { it.name?.contains("undeclared-bus") == true })
                assertTrue(
                    allLogs.none {
                        it.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED)?.contains("undeclared-bus") == true
                    },
                )

                // Hosted rejecting state accepted "accepted" and dropped "rejected"
                assertTrue(
                    cl1.events.orEmpty().any {
                        it.name == "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}hosted-reject" &&
                            it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "accepted"
                    },
                )
                assertTrue(
                    cl1.events.orEmpty().none {
                        it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "rejected"
                    },
                )

                // Declared attribute filtering: at most 7 valid keys; emb-states keeps state's emb.type, replay keeps SDK's "state"
                val attrEvent = cl1.events.orEmpty().single {
                    it.name == "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}attr-state" &&
                        it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE) == "changed"
                }
                assertEquals("kept", attrEvent.attributes?.findAttributeValue("custom.ok"))
                assertEquals("state-supplied-type", attrEvent.attributes?.findAttributeValue("emb.type"))
                assertEquals("v7", attrEvent.attributes?.findAttributeValue("k7"))
                assertNull(attrEvent.attributes?.findAttributeValue("k8"))
                assertNull(attrEvent.attributes?.findAttributeValue("undeclared.key"))
                assertNull(attrEvent.attributes?.findAttributeValue("emb.app.state.bad"))
                assertNull(attrEvent.attributes?.findAttributeValue("emb.state.bad"))

                val replayAttrEvent = logExporter.exportedLogs.single {
                    it.eventName == StateV2Constants.EVENT_NAME_CHANGE &&
                        it.attributes[StateV2Constants.ATTR_NAME] == "attr-state" &&
                        it.attributes[StateV2Constants.ATTR_NEW_VALUE] == "changed"
                }
                assertEquals("kept", replayAttrEvent.attributes["custom.ok"])
                assertEquals(EmbType.State.value, replayAttrEvent.attributes[EmbType.State.key])

                // Limit-refused changes produce no replay change events
                assertTrue(
                    logExporter.exportedLogs.none {
                        it.eventName == StateV2Constants.EVENT_NAME_CHANGE &&
                            it.attributes[StateV2Constants.ATTR_NEW_VALUE] == "burst-104"
                    },
                )

                // Truncation to 1997 + "..." and duplicate past truncation dropped as repeat
                val truncatedScreenEvents = cl1.events.orEmpty().filter {
                    it.name == "${StateV2Constants.CHANGE_LOG_EVENT_PREFIX}screen-automatic" &&
                        it.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE)?.endsWith("...") == true
                }
                assertEquals(1, truncatedScreenEvents.size)
                assertEquals(2000, truncatedScreenEvents.single().attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE)?.length)

                // Older network status and low power spans are still sent alongside state capture
                assertTrue(part1.data.spans.orEmpty().any { it.name == "emb-network-status" })
                assertTrue(part1.findSpansOfType(EmbType.System.LowPower).isNotEmpty())

                // Log after state limit carries true latest value
                assertTrue(
                    checkNotNull(afterStateLimitLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                        .contains("test=burst-104"),
                )

                // Part 2 reached the 10,000 global limit
                val cl2 = part2.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                assertEquals(10_000, cl2.events.orEmpty().size)
                assertEquals("10000", cl2.attributes?.findAttributeValue(StateV2Constants.ATTR_GLOBAL_CHANGE_LIMIT))
                val droppedTotal = checkNotNull(cl2.attributes?.findAttributeValue(StateV2Constants.ATTR_DROPPED_CHANGES)).toInt()
                val droppedHigh = checkNotNull(
                    cl2.attributes?.findAttributeValue("${StateV2Constants.PREFIX_DROPPED_COUNT}high-limit"),
                ).toInt()
                assertTrue("Expected at least 5 refused changes, got $droppedTotal", droppedTotal >= 5)
                assertTrue("Expected high-limit dropped count >= 5, got $droppedHigh", droppedHigh >= 5)
                assertEquals("g-10004", cl2.attributes?.findAttributeValue("${StateV2Constants.PREFIX_FINAL_VALUE}high-limit"))

                val afterGlobalLimitLog = allLogs.single { it.body == "after-global-limit" }
                val afterGlobalLimitSeq = checkNotNull(afterGlobalLimitLog.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ))
                assertEquals(
                    afterGlobalLimitSeq,
                    cl2.attributes?.findAttributeValue("${StateV2Constants.PREFIX_FINAL_SEQ}high-limit"),
                )
                assertTrue(
                    checkNotNull(afterGlobalLimitLog.attributes?.findAttributeValue(StateV2Constants.ATTR_PACKED))
                        .contains("high-limit=g-10004"),
                )
                assertTrue(
                    logExporter.exportedLogs.none {
                        it.eventName == StateV2Constants.EVENT_NAME_CHANGE &&
                            it.attributes[StateV2Constants.ATTR_NEW_VALUE] == "g-10004"
                    },
                )
            },
        )
    }

    @Test
    fun `twelve hundred state changes with 100 char values compress below 3MB`() {
        val random = Random(42L)
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        fun randomValue(len: Int): String = buildString(len) {
            repeat(len) { append(alphabet[random.nextInt(alphabet.length)]) }
        }

        testRule.runTest(
            persistedRemoteConfig = v2RemoteConfig,
            testCaseAction = {
                recordSession {
                    val network = findDataSource<NetworkStateDataSource>()
                    val power = findDataSource<PowerStateDataSource>()
                    val nav = findDataSource<NavigationStateDataSource>()
                    val testSource = findDataSource<TestStateDataSource>()

                    repeat(100) { i ->
                        clock.tick(1L)
                        testSource.onStateChange(randomValue(100), clock.now())
                        val status = if (i % 2 == 0) ConnectivityStatus.Wifi(true) else ConnectivityStatus.None
                        network.onNetworkConnectivityStatusChanged(status)
                        val mode = if (i % 2 == 0) {
                            SchemaType.PowerState.PowerMode.LOW
                        } else {
                            SchemaType.PowerState.PowerMode.NORMAL
                        }
                        power.onStateChange(mode, clock.now())
                    }
                    repeat(1000) {
                        clock.tick(1L)
                        nav.onStateChange(SchemaType.NavigationState.Screen.Named(randomValue(100)), clock.now())
                    }
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val cl = envelope.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
                assertTrue(cl.events.orEmpty().size >= 1200)

                val out = ByteArrayOutputStream()
                GZIPOutputStream(out).use { gzip ->
                    EmbraceSerializer().toJson(envelope, Envelope.sessionEnvelopeSerializer, gzip)
                }
                val compressedBytes = out.size()
                assertTrue(
                    "Compressed full session payload was $compressedBytes bytes, expected < 3MB",
                    compressedBytes < 3 * 1024 * 1024,
                )
            },
        )
    }

    private fun replayChangeLog(changeLog: Span, targetSeq: Long): Map<String, Pair<String, Boolean>> {
        val state = LinkedHashMap<String, Pair<String, Boolean>>()
        val attrs = changeLog.attributes.orEmpty()
        for (attr in attrs) {
            val key = attr.key ?: continue
            if (key.startsWith(StateV2Constants.PREFIX_INITIAL_VALUE)) {
                val name = key.removePrefix(StateV2Constants.PREFIX_INITIAL_VALUE)
                val isSystem = attrs.findAttributeValue("${StateV2Constants.PREFIX_INITIAL_VALUE_TYPE}$name") ==
                    StateV2Constants.VALUE_TYPE_SYSTEM
                state[name] = attr.data.orEmpty() to isSystem
            }
        }
        for (event in changeLog.events.orEmpty()) {
            val seq = event.attributes?.findAttributeValue(StateV2Constants.ATTR_SEQ)?.toLong() ?: continue
            if (seq > targetSeq) {
                break
            }
            val name = event.name?.removePrefix(StateV2Constants.CHANGE_LOG_EVENT_PREFIX) ?: continue
            val value = event.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE).orEmpty()
            val isSystem = event.attributes?.findAttributeValue(StateV2Constants.ATTR_NEW_VALUE_TYPE) ==
                StateV2Constants.VALUE_TYPE_SYSTEM
            state[name] = value to isSystem
        }
        return state
    }

    private fun parsePacked(packed: String): Map<String, Pair<String, Boolean>> {
        val result = LinkedHashMap<String, Pair<String, Boolean>>()
        var i = 0
        while (i < packed.length) {
            val nameBuf = StringBuilder()
            var isSystem = false
            while (i < packed.length) {
                val c = packed[i]
                if (c == '\\' && i + 1 < packed.length) {
                    nameBuf.append(packed[i + 1])
                    i += 2
                } else if (c == '=' || c == '~') {
                    isSystem = c == '~'
                    i++
                    break
                } else {
                    nameBuf.append(c)
                    i++
                }
            }
            val valBuf = StringBuilder()
            while (i < packed.length) {
                val c = packed[i]
                if (c == '\\' && i + 1 < packed.length) {
                    valBuf.append(packed[i + 1])
                    i += 2
                } else if (c == ';') {
                    i++
                    break
                } else {
                    valBuf.append(c)
                    i++
                }
            }
            result[nameBuf.toString()] = valBuf.toString() to isSystem
        }
        return result
    }

    private class HighLimitState(value: String) : SchemaType.State<String>(value, "high-limit")
    private class HighLimitTestStateDataSource(args: InstrumentationArgs) : StateDataSource<String>(
        args = args,
        stateTypeFactory = ::HighLimitState,
        defaultValue = "init",
        maxTransitions = 10_500,
    )

    private class AttrState(value: String) : SchemaType.State<String>(value, "attr-state")
    private class AttributeTestStateDataSource(args: InstrumentationArgs) : StateDataSource<String>(
        args = args,
        stateTypeFactory = ::AttrState,
        defaultValue = "init",
    ) {
        override val declaredAttributeKeys: List<String> = listOf(
            "custom.ok",
            "emb.type",
            "k3",
            "k4",
            "k5",
            "k6",
            "k7",
            "k8",
            "emb.app.state.bad",
            "emb.state.bad",
            "   ",
        )
    }

    private class EmptyFirstState(value: String) : SchemaType.State<String>(value, "empty-first")
    private class EmptyFirstValueTestStateDataSource(args: InstrumentationArgs) : StateDataSource<String>(
        args = args,
        stateTypeFactory = ::EmptyFirstState,
        defaultValue = "",
    ) {
        override val acceptsHostedReports: Boolean = true
        override fun parseHostedValue(text: String): String = text
    }

    private class HostedRejectState(value: String) : SchemaType.State<String>(value, "hosted-reject")
    private class HostedRejectingTestStateDataSource(args: InstrumentationArgs) : StateDataSource<String>(
        args = args,
        stateTypeFactory = ::HostedRejectState,
        defaultValue = "init",
    ) {
        override val acceptsHostedReports: Boolean = true
        override fun parseHostedValue(text: String): String? = text.takeUnless { it == "rejected" }
    }
}
