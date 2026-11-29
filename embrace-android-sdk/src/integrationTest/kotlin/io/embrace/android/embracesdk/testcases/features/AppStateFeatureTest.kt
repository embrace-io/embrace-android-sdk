package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.kotlin.aliases.OtelJavaLogRecordData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * App state captured by the recorder, run through the whole SDK with the Kotlin OpenTelemetry implementation and multi-file
 * persistence.
 */
@RunWith(RobolectricTestRunner::class)
internal class AppStateFeatureTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(
            workersToFake = listOf(Worker.Background.NonIoRegWorker),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
        }
    }

    private val enabled = RemoteConfig(
        pctStateCaptureEnabledV2 = 100.0f,
        pctMultiFilePersistenceEnabled = 100.0f,
        pctAppStateEnabled = 100.0f,
    )

    @Test
    fun `a session part carries one change log in sequence order and no per-state spans`() {
        testRule.runTest(
            persistedRemoteConfig = enabled,
            testCaseAction = {
                recordSession {
                    report("foo")
                    report("bar")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertTrue(part.findSpansByName("emb-state-test").isEmpty())
                val changeLog = part.findSpanByName("emb-states")
                assertEquals("state", changeLog.attr("emb.type"))
                assertEquals("true", changeLog.attr("emb.private"))
                assertEquals("UNKNOWN", changeLog.attr("emb.app.state.initial_value.test"))
                assertNull(changeLog.attr("emb.app.state.truncated"))

                val seqs = changeLog.events.orEmpty().map { checkNotNull(it.attr("emb.app.state.seq")).toLong() }
                assertEquals(seqs.sorted(), seqs)
                assertEquals(seqs.size, seqs.toSet().size)
                assertTrue(seqs.first() > checkNotNull(changeLog.attr("emb.app.state.initial_seq")).toLong())
                assertEquals(listOf("foo", "bar"), changeLog.changesOf("test").map { it.attr("emb.app.state.new_value") })
            },
        )
    }

    @Test
    fun `a log carries the packed stamp in the payload and plain values for the app's exporter`() {
        testRule.runTest(
            persistedRemoteConfig = enabled,
            testCaseAction = {
                recordSession {
                    report("a=b;c")
                    embrace.logMessage("stamped", Severity.INFO)
                }
            },
            assertAction = {
                val log = getLogEnvelopes(1).single().logNamed("stamped")
                val packed = checkNotNull(log.attr("emb.app.state.packed"))
                assertTrue(packed, packed.contains("test=a\\=b\\;c"))
                assertNotNull(log.attr("emb.app.state.seq"))
                assertNull(log.attr("emb.app.state.value.test"))
                assertNull(log.attr("emb.state.test"))

                val changeLog = getSingleSessionEnvelope().findSpanByName("emb-states")
                val change = changeLog.changesOf("test").single()
                assertEquals(change.attr("emb.app.state.seq"), log.attr("emb.app.state.seq"))
            },
            otelExportAssertion = {
                val exported = awaitLogs(1) { it.bodyValue?.asString() == "stamped" }.single()
                assertEquals("a=b;c", exported.attr("emb.app.state.value.test"))
                assertTrue(exported.attr("emb.app.state.seq") is Long)
                assertNull(exported.attr("emb.app.state.packed"))
            },
        )
    }

    @Test
    fun `a span carries the numbers of the snapshots at its start and end, which the change log resolves`() {
        testRule.runTest(
            persistedRemoteConfig = enabled,
            testCaseAction = {
                recordSession {
                    report("before")
                    val span = checkNotNull(embrace.startSpan("linked"))
                    report("during")
                    clock.tick(100)
                    span.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val span = part.findSpanByName("linked")
                val changeLog = part.findSpanByName("emb-states")
                val start = checkNotNull(span.attr("emb.app.state.seq")).toLong()
                val end = checkNotNull(span.attr("emb.app.state.end_seq")).toLong()
                assertEquals("before", changeLog.valueAt("test", start))
                assertEquals("during", changeLog.valueAt("test", end))
            },
            otelExportAssertion = {
                val exported = awaitSpans(1) { it.name == "linked" }.single()
                val seq = exported.attributes.asMap().entries.single { it.key.key == "emb.app.state.seq" }.value
                assertTrue(seq is Long)
                assertFalse(exported.attributes.asMap().keys.any { it.key.startsWith("emb.app.state.value.") })
            },
        )
    }

    @Test
    fun `a change made with no session part is counted in the next change log but not listed`() {
        testRule.runTest(
            persistedRemoteConfig = enabled,
            testCaseAction = {
                recordSession { report("first") }
                report("between")
                recordSession { report("second") }
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2).map { it.findSpanByName("emb-states") }
                assertEquals(listOf("first"), first.changesOf("test").map { it.attr("emb.app.state.new_value") })
                assertEquals(listOf("second"), second.changesOf("test").map { it.attr("emb.app.state.new_value") })
                assertEquals("1", second.attr("emb.app.state.not_in_session_count.test"))
                assertEquals("between", second.attr("emb.app.state.initial_value.test"))

                // the next part continues from where the last one closed, plus the changes made in between
                val firstClosed = first.events.orEmpty().maxOf { checkNotNull(it.attr("emb.app.state.seq")).toLong() }
                val notInSession = second.attributes.orEmpty()
                    .filter { it.key?.startsWith("emb.app.state.not_in_session_count.") == true }
                    .sumOf { checkNotNull(it.data).toLong() }
                assertEquals(firstClosed + notInSession, checkNotNull(second.attr("emb.app.state.initial_seq")).toLong())
            },
        )
    }

    @Test
    fun `past a state's limit the change log counts unlisted changes and a log keeps the true value`() {
        val values = (1..105).map { "v$it" }
        testRule.runTest(
            persistedRemoteConfig = enabled,
            testCaseAction = {
                recordSession {
                    values.forEach { report(it) }
                    embrace.logMessage("after the limit", Severity.INFO)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findSpanByName("emb-states")
                assertEquals(100, changeLog.changesOf("test").size)
                assertEquals("100", changeLog.attr("emb.app.state.change_limit.test"))
                assertEquals("5", changeLog.attr("emb.app.state.dropped_count.test"))
                assertEquals("v105", changeLog.attr("emb.app.state.final_value.test"))
                assertNotNull(changeLog.attr("emb.app.state.final_seq.test"))
                val log = getLogEnvelopes(1).single().logNamed("after the limit")
                assertTrue(checkNotNull(log.attr("emb.app.state.packed")).contains("test=v105"))
            },
        )
    }

    @Test
    fun `an app's log exporter gets a numbered change event per listed change and a snapshot when a part opens`() {
        testRule.runTest(
            persistedRemoteConfig = enabled,
            testCaseAction = {
                recordSession { report("exported") }
            },
            otelExportAssertion = {
                val change = awaitLogs(1) {
                    it.attr("emb.app.state.name") == "test" && it.attr("emb.app.state.new_value") == "exported"
                }.single()
                assertEquals("state", change.attr("emb.type"))
                assertEquals("UNKNOWN", change.attr("emb.app.state.previous_value"))
                assertTrue(change.attr("emb.app.state.seq") is Long)
                assertNull(change.attr("emb.app.state.packed"))
                assertNull(change.attr("emb.session_part_id"))

                val snapshot = awaitLogs(1) { it.attr("emb.app.state.value.test") != null && it.attr("emb.app.state.name") == null }
                    .first()
                assertEquals("UNKNOWN", snapshot.attr("emb.app.state.value.test"))
            },
        )
    }

    @Test
    fun `a hosted report for a declared state changes it, and one for an undeclared name changes nothing`() {
        testRule.runTest(
            persistedRemoteConfig = enabled,
            testCaseAction = {
                recordSession {
                    clock.tick(100)
                    val internal = EmbraceInternalApi.internalInterface
                    internal.reportState("test", "from-hosted", internal.getSdkCurrentTimeMs())
                    internal.reportState("not-declared", "ignored", internal.getSdkCurrentTimeMs())
                    embrace.logMessage("after hosted", Severity.INFO)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findSpanByName("emb-states")
                assertEquals(listOf("from-hosted"), changeLog.changesOf("test").map { it.attr("emb.app.state.new_value") })
                assertTrue(changeLog.events.orEmpty().none { it.name == "emb-state-not-declared" })
                val packed = checkNotNull(getLogEnvelopes(1).single().logNamed("after hosted").attr("emb.app.state.packed"))
                assertTrue(packed.contains("test=from-hosted"))
                assertFalse(packed.contains("not-declared"))
            },
        )
    }

    @Test
    fun `with the switch off the session part is unchanged`() {
        testRule.runTest(
            persistedRemoteConfig = enabled.copy(pctAppStateEnabled = 0.0f),
            testCaseAction = {
                recordSession {
                    report("foo")
                    embrace.logMessage("unstamped", Severity.INFO)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertTrue(part.findSpansByName("emb-states").isEmpty())
                assertEquals(1, part.findSpansByName("emb-state-test").size)
                assertTrue(part.data.spans.orEmpty().none { span -> span.hasAppStateKey() })
                val log = getLogEnvelopes(1).single().logNamed("unstamped")
                assertEquals("foo", log.attr("emb.state.test"))
                assertTrue(log.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.") == true })
            },
        )
    }

    @Test
    fun `with the state capture switch off the recorder does not run`() {
        testRule.runTest(
            persistedRemoteConfig = enabled.copy(pctStateCaptureEnabledV2 = 0.0f),
            testCaseAction = {
                recordSession {
                    embrace.logMessage("no state", Severity.INFO)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertTrue(part.findSpansByName("emb-states").isEmpty())
                assertTrue(part.data.spans.orEmpty().none { span -> span.hasAppStateKey() })
                val log = getLogEnvelopes(1).single().logNamed("no state")
                assertTrue(log.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.") == true })
            },
        )
    }

    private fun EmbraceActionInterface.report(value: String) {
        clock.tick(100)
        findDataSource<TestStateDataSource>().onStateChange(value, clock.now())
    }
}

internal fun Span.attr(key: String): String? = attributes?.firstOrNull { it.key == key }?.data

internal fun SpanEvent.attr(key: String): String? = attributes?.firstOrNull { it.key == key }?.data

internal fun Log.attr(key: String): String? = attributes?.firstOrNull { it.key == key }?.data

internal fun OtelJavaLogRecordData.attr(key: String): Any? = attributes.asMap().entries.firstOrNull { it.key.key == key }?.value

internal fun Span.changesOf(state: String): List<SpanEvent> = events.orEmpty().filter { it.name == "emb-state-$state" }

internal fun Span.hasAppStateKey(): Boolean = attributes.orEmpty().any { it.key?.startsWith("emb.app.state.") == true }

internal fun Envelope<LogPayload>.logNamed(body: String): Log = checkNotNull(data.logs).single { it.body == body }

/**
 * A state's value at [seq], computed by replaying a change log from its opening values.
 */
internal fun Span.valueAt(state: String, seq: Long): String? {
    var value = attr("emb.app.state.initial_value.$state")
    changesOf(state).forEach { change ->
        if (checkNotNull(change.attr("emb.app.state.seq")).toLong() <= seq) {
            value = change.attr("emb.app.state.new_value")
        }
    }
    return value
}
