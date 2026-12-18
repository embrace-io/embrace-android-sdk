@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.instance

import io.embrace.android.embracesdk.UserSessionListener
import io.embrace.android.embracesdk.api.SdkApi
import io.embrace.android.embracesdk.experiments.TrackedExperiment
import io.embrace.android.embracesdk.experiments.TrackedFeatureFlag
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.capture.experiment.ExperimentApiCall
import io.embrace.android.embracesdk.internal.capture.experiment.ExperimentKind
import io.embrace.android.embracesdk.internal.capture.experiment.TrackedData
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.config.resolved.ExperimentConfig
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.invalidEmbraceSpanContext
import io.embrace.android.embracesdk.session.UserSessionEventListener
import io.embrace.android.embracesdk.spans.EmbraceSpanEvent
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.spans.SpanDsl
import io.opentelemetry.kotlin.NoopOpenTelemetry
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class BufferingSdkInstanceTest {

    private lateinit var clock: FakeClock
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var target: RecordingSdkApi
    private lateinit var replayed: MutableList<List<ExperimentApiCall>>
    private lateinit var instance: BufferingSdkInstance

    @Before
    fun setUp() {
        clock = FakeClock(currentTime = 1000L)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        target = RecordingSdkApi()
        replayed = mutableListOf()
        instance = BufferingSdkInstance(clock, errorHandler)
    }

    @Test
    fun `applicationInitStart records the first timestamp only`() {
        assertNull(instance.applicationInitStartMs)
        instance.applicationInitStart()
        clock.tick(100)
        instance.applicationInitStart()
        assertEquals(1000L, instance.applicationInitStartMs)
    }

    @Test
    fun `getSdkCurrentTimeMs returns the clock time`() {
        assertEquals(1000L, instance.getSdkCurrentTimeMs())
    }

    @Test
    fun `completed span timed with getSdkCurrentTimeMs replays with its original times`() {
        val startMs = instance.getSdkCurrentTimeMs()
        clock.tick(100)
        instance.recordCompletedSpan("span", startMs, instance.getSdkCurrentTimeMs())
        clock.tick(500)
        instance.drainCompletedSpans(target)
        assertEquals(listOf("span:1000-1100"), target.calls)
    }

    @Test
    fun `getOpenTelemetry returns noop`() {
        assertSame(NoopOpenTelemetry, instance.getOpenTelemetry())
    }

    @Test
    fun `completed spans are buffered and replayed when drained`() {
        assertTrue(instance.recordCompletedSpan("span", 1, 2))
        assertTrue(target.calls.isEmpty())
        instance.drainCompletedSpans(target)
        assertEquals(listOf("span:1-2"), target.calls)
    }

    @Test
    fun `completed spans after draining are forwarded with the target result`() {
        instance.drainCompletedSpans(target)
        target.recordResult = false
        assertFalse(instance.recordCompletedSpan("span", 1, 2))
        assertEquals(listOf("span:1-2"), target.calls)
    }

    @Test
    fun `completed span buffer is bounded`() {
        repeat(MAX_BUFFERED_SPAN_CALLS) {
            assertTrue(instance.recordCompletedSpan("span-$it", 1, 2))
        }
        assertFalse(instance.recordCompletedSpan("dropped", 1, 2))
        instance.drainCompletedSpans(target)
        assertEquals(MAX_BUFFERED_SPAN_CALLS, target.calls.size)
    }

    @Test
    fun `spans the started SDK would reject are not buffered and do not use a slot or run their action`() {
        var actionRuns = 0
        repeat(MAX_BUFFERED_SPAN_CALLS) {
            assertFalse(instance.recordCompletedSpan("noop-parent", 1, 2, parent = NoopEmbraceSdkSpan) { actionRuns++ })
            assertFalse(instance.recordCompletedSpan("ends-first", 200, 100) { actionRuns++ })
        }
        assertEquals(0, actionRuns)

        val startNanos = 1_700_000_000_000_000_000L
        val endMs = 1_700_000_000_001L
        assertTrue(instance.recordCompletedSpan("invalid-context-parent", 1, 2, parent = invalidEmbraceSpanContext))
        assertTrue(instance.recordCompletedSpan("zero-duration", 2, 2))
        assertTrue(instance.recordCompletedSpan("nanos-start", startNanos, endMs))
        instance.drainCompletedSpans(target)
        assertEquals(
            listOf("invalid-context-parent:1-2", "zero-duration:2-2", "nanos-start:$startNanos-$endMs"),
            target.calls,
        )
    }

    @Test
    fun `experiment calls are replayed in one go when drained`() {
        instance.trackExperiments(
            listOf(
                instance.createExperiment("exp1", "v1", 10L),
                instance.createExperiment("exp2", null, 11L),
            ),
        )
        instance.trackExperiment("exp3", "v2", 12L)
        instance.trackFeatureFlag("flag1", "on", 13L)
        instance.trackFeatureFlags(listOf(instance.createFeatureFlag("flag2", null, 14L)))
        instance.untrackExperiments(listOf("exp1", "exp2"), 20L)
        instance.untrackExperiment("exp3", 21L)
        instance.untrackFeatureFlags(listOf("flag1"), 22L)
        instance.untrackFeatureFlag("flag2", 23L)
        drainExperiments()

        assertEquals(
            listOf(
                listOf(
                    ExperimentApiCall.Track(
                        listOf(TrackedData.experiment("exp1", 10L, "v1"), TrackedData.experiment("exp2", 11L, null)),
                    ),
                    ExperimentApiCall.Track(listOf(TrackedData.experiment("exp3", 12L, "v2"))),
                    ExperimentApiCall.Track(listOf(TrackedData.featureFlag("flag1", 13L, "on"))),
                    ExperimentApiCall.Track(listOf(TrackedData.featureFlag("flag2", 14L, null))),
                    ExperimentApiCall.Untrack(ExperimentKind.Experiment, listOf("exp1", "exp2"), 20L),
                    ExperimentApiCall.Untrack(ExperimentKind.Experiment, listOf("exp3"), 21L),
                    ExperimentApiCall.Untrack(ExperimentKind.FeatureFlag, listOf("flag1"), 22L),
                    ExperimentApiCall.Untrack(ExperimentKind.FeatureFlag, listOf("flag2"), 23L),
                ),
            ),
            replayed,
        )
        assertTrue(target.calls.isEmpty())
    }

    @Test
    fun `omitted experiment timestamps are captured when the call is buffered`() {
        val callTime = clock.now()
        instance.trackExperiment("exp1")
        instance.untrackFeatureFlag("flag1")
        clock.tick(500)
        drainExperiments()

        assertEquals(
            listOf(
                ExperimentApiCall.Track(listOf(TrackedData.experiment("exp1", callTime, null))),
                ExperimentApiCall.Untrack(ExperimentKind.FeatureFlag, listOf("flag1"), callTime),
            ),
            replayed.single(),
        )
    }

    @Test
    fun `experiment buffer admits entries up to the absolute record limit, keeping the earliest`() {
        repeat(MAX_BUFFERED_EXPERIMENT_ENTRIES - 1) {
            instance.trackExperiment("exp-$it", startedAtMs = 1L)
        }
        instance.trackExperiments(
            listOf(instance.createExperiment("exp-kept", startedAtMs = 1L), instance.createExperiment("exp-dropped")),
        )
        instance.trackExperiment("exp-after-full", startedAtMs = 1L)

        drainExperiments()

        val ids = replayed.single().flatMap { (it as ExperimentApiCall.Track).data }.map { it.id }
        assertEquals(MAX_BUFFERED_EXPERIMENT_ENTRIES, ids.size)
        assertTrue(ids.contains("exp-kept"))
        assertFalse(ids.contains("exp-dropped"))
        assertFalse(ids.contains("exp-after-full"))
    }

    @Test
    fun `empty experiment calls are not buffered`() {
        instance.trackExperiments(emptyList())
        instance.untrackExperiments(emptyList())
        instance.trackFeatureFlags(emptyList())
        instance.untrackFeatureFlags(emptyList())
        drainExperiments()
        assertTrue(replayed.isEmpty())
    }

    @Test
    fun `experiment calls after draining are forwarded`() {
        drainExperiments()
        instance.trackExperiment("exp1", "v1", 10L)
        instance.untrackFeatureFlag("flag1", 20L)

        assertEquals(listOf("track_experiments:exp1", "untrack_feature_flags:flag1@20"), target.calls)
        assertTrue(replayed.isEmpty())
    }

    @Test
    fun `calls are ignored after close whether or not their group was drained`() {
        instance.drainCompletedSpans(target)
        instance.trackExperiment("buffered", startedAtMs = 1L)
        instance.userIdentifier = "buffered"
        instance.close()

        assertFalse(instance.recordCompletedSpan("span", 1, 2))
        instance.trackExperiment("exp1", startedAtMs = 1L)
        instance.applicationInitStart()
        instance.userIdentifier = "dropped"
        drainExperiments()
        instance.drainUserIdentifier(target)

        assertTrue(target.calls.isEmpty())
        assertTrue(replayed.isEmpty())
        assertNull(instance.applicationInitStartMs)
    }

    @Test
    fun `groups drain independently`() {
        instance.recordCompletedSpan("span", 1, 2)
        instance.trackExperiment("exp1", startedAtMs = 1L)
        instance.drainCompletedSpans(target)
        instance.drainUserIdentifier(target)

        assertEquals(listOf("span:1-2"), target.calls)
        assertTrue(replayed.isEmpty())
    }

    /**
     * The buffer persists nothing, so disabling it does everything closing it does and no more.
     */
    @Test
    fun `calls are ignored after disable`() {
        instance.recordCompletedSpan("buffered", 1, 2)
        instance.disable()

        assertFalse(instance.recordCompletedSpan("span", 1, 2))
        instance.drainCompletedSpans(target)

        assertTrue(target.calls.isEmpty())
    }

    @Test
    fun `calls made during a replay are replayed in a later round, in order`() {
        instance.trackExperiment("exp1", startedAtMs = 1L)

        instance.drainExperimentCalls(target) { calls ->
            replayed.add(calls)
            if (replayed.size == 1) {
                instance.trackExperiment("exp2", startedAtMs = 2L)
            }
        }
        instance.trackExperiment("exp3", startedAtMs = 3L)

        assertEquals(
            listOf(
                listOf(ExperimentApiCall.Track(listOf(TrackedData.experiment("exp1", 1L, null)))),
                listOf(ExperimentApiCall.Track(listOf(TrackedData.experiment("exp2", 2L, null)))),
            ),
            replayed,
        )
        assertEquals(listOf("track_experiments:exp3"), target.calls)
    }

    @Test
    fun `callers do not wait for a replay to finish`() {
        val replayStarted = CountDownLatch(1)
        val releaseReplay = CountDownLatch(1)
        instance.trackExperiment("exp1", startedAtMs = 1L)

        val drainer = thread {
            instance.drainExperimentCalls(target) { calls ->
                replayed.add(calls)
                if (replayed.size == 1) {
                    replayStarted.countDown()
                    releaseReplay.await(5, TimeUnit.SECONDS)
                }
            }
        }
        assertTrue(replayStarted.await(5, TimeUnit.SECONDS))

        val caller = thread { instance.trackExperiment("exp2", startedAtMs = 2L) }
        caller.join(5000)
        assertFalse(caller.isAlive)

        releaseReplay.countDown()
        drainer.join(5000)
        assertFalse(drainer.isAlive)
        assertEquals(
            listOf(ExperimentApiCall.Track(listOf(TrackedData.experiment("exp2", 2L, null)))),
            replayed[1],
        )
        assertTrue(target.calls.isEmpty())
    }

    @Test
    fun `span cap is a running total across drain rounds`() {
        repeat(MAX_BUFFERED_SPAN_CALLS) {
            instance.recordCompletedSpan("span-$it", 1, 2)
        }
        var lateResult: Boolean? = null
        target.onRecordCompletedSpan = {
            if (lateResult == null) {
                lateResult = instance.recordCompletedSpan("late", 1, 2)
            }
        }
        instance.drainCompletedSpans(target)

        assertEquals(false, lateResult)
        assertEquals(MAX_BUFFERED_SPAN_CALLS, target.calls.size)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `buffered spans are not affected by later changes to the caller's data`() {
        val attributes = mutableMapOf("key" to "value")
        val eventAttributes = mutableMapOf("eventKey" to "eventValue")
        val events = mutableListOf(checkNotNull(EmbraceSpanEvent.create("event", 5L, eventAttributes)))
        instance.recordCompletedSpan("span", 1, 2, attributes = attributes, events = events)

        attributes["key"] = "changed"
        eventAttributes["eventKey"] = "changed"
        events.clear()
        instance.drainCompletedSpans(target)

        val span = target.spans.single()
        assertEquals(mapOf("key" to "value"), span.attributes)
        assertEquals(listOf(Triple("event", 5L, mapOf("eventKey" to "eventValue"))), span.events)
    }

    @Test
    fun `buffered span action runs once when called and replays on drain`() {
        val link = NoopEmbraceSdkSpan
        val eventAttributes = mutableMapOf<String, Any>("eventKey" to "eventValue")
        var invocations = 0
        instance.recordCompletedSpan("span", 1, 2) {
            invocations++
            setAttribute("key", "value")
            addEvent("event", attributes = eventAttributes)
            addLink(link)
        }
        eventAttributes["eventKey"] = "changed"
        clock.tick(100)
        instance.drainCompletedSpans(target)

        assertEquals(1, invocations)
        val span = target.spans.single()
        assertEquals(mapOf("key" to "value"), span.attributes)
        assertEquals(listOf(Triple("event", 1000L, mapOf("eventKey" to "eventValue"))), span.events)
        assertEquals(listOf(link), span.links)
    }

    @Test
    fun `buffered span actions retain at most the custom event limit and stop running once the buffer is full`() {
        val maxEvents = OtelLimitsConfigImpl.getMaxCustomEventCount()
        repeat(MAX_BUFFERED_SPAN_CALLS) {
            assertTrue(
                instance.recordCompletedSpan("span-$it", 1, 2) {
                    repeat(10_000) { addEvent("event") }
                },
            )
        }
        var ran = false
        assertFalse(instance.recordCompletedSpan("dropped", 1, 2) { ran = true })
        assertFalse(ran)

        instance.drainCompletedSpans(target)
        assertEquals(MAX_BUFFERED_SPAN_CALLS, target.spans.size)
        target.spans.forEach { assertEquals(maxEvents, it.events.size) }
    }

    @Test
    fun `buffered span action stops recording past the custom limits`() {
        val limits = OtelLimitsConfigImpl
        val results = mutableListOf<Boolean>()
        instance.recordCompletedSpan("span", 1, 2) {
            repeat(limits.getMaxCustomAttributeCount() + 1) { results.add(setAttribute("key-$it", it)) }
            repeat(limits.getMaxCustomEventCount()) { results.add(addEvent("event")) }
            results.add(recordException(IllegalStateException()))
            repeat(limits.getMaxCustomLinkCount() + 1) { results.add(addLink(NoopEmbraceSdkSpan)) }
        }
        instance.drainCompletedSpans(target)

        assertEquals(3, results.count { !it })
        val span = target.spans.single()
        assertEquals(limits.getMaxCustomAttributeCount(), span.attributes.size)
        assertFalse(span.attributes.containsKey("key-${limits.getMaxCustomAttributeCount()}"))
        assertEquals(limits.getMaxCustomEventCount(), span.events.size)
        assertEquals(limits.getMaxCustomLinkCount(), span.links.size)
    }

    @Test
    fun `buffered invalid link without attributes or trace state is rejected without using a slot`() {
        val results = mutableListOf<Boolean>()
        instance.recordCompletedSpan("span", 1, 2) {
            repeat(OtelLimitsConfigImpl.getMaxCustomLinkCount()) { results.add(addLink(invalidEmbraceSpanContext)) }
            results.add(addLink(NoopEmbraceSdkSpan))
            results.add(addLink(invalidEmbraceSpanContext, mapOf("key" to "value")))
        }
        instance.drainCompletedSpans(target)

        assertEquals(OtelLimitsConfigImpl.getMaxCustomLinkCount(), results.count { !it })
        assertTrue(results.takeLast(2).all { it })
        assertEquals(listOf(NoopEmbraceSdkSpan, invalidEmbraceSpanContext), target.spans.single().links)
    }

    @Test
    fun `span actions still run after draining a full buffer`() {
        repeat(MAX_BUFFERED_SPAN_CALLS) { instance.recordCompletedSpan("span-$it", 1, 2) }
        instance.drainCompletedSpans(target)
        var ran = false
        assertTrue(instance.recordCompletedSpan("forwarded", 1, 2) { ran = true })
        assertTrue(ran)
    }

    @Test
    fun `buffered exception replays as an exception event with its original time`() {
        val exception = IllegalStateException("boom")
        instance.recordCompletedSpan("span", 1, 2) {
            recordException(exception, mapOf("key" to "value"))
        }
        clock.tick(100)
        instance.drainCompletedSpans(target)

        val (name, timestampMs, attributes) = target.spans.single().events.single()
        assertEquals("exception", name)
        assertEquals(1000L, timestampMs)
        assertEquals("value", attributes["key"])
        assertEquals("java.lang.IllegalStateException", attributes[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("boom", attributes[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertEquals(
            listOf(
                ExceptionAttributes.EXCEPTION_TYPE,
                ExceptionAttributes.EXCEPTION_MESSAGE,
                ExceptionAttributes.EXCEPTION_STACKTRACE,
                "key",
            ),
            attributes.keys.toList(),
        )
    }

    @Test
    fun `buffered experiment calls are not affected by later changes to the caller's data`() {
        val experiments = mutableListOf(instance.createExperiment("exp1", "v1", 1L))
        val ids = mutableListOf("exp1")
        instance.trackExperiments(experiments)
        instance.untrackExperiments(ids, 2L)

        experiments.clear()
        ids[0] = "changed"
        drainExperiments()

        assertEquals(
            listOf(
                ExperimentApiCall.Track(listOf(TrackedData.experiment("exp1", 1L, "v1"))),
                ExperimentApiCall.Untrack(ExperimentKind.Experiment, listOf("exp1"), 2L),
            ),
            replayed.single(),
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun `a throw while buffering a span does not use up the cap`() {
        val throwingAttributes = object : AbstractMap<String, String>() {
            override val entries: Set<Map.Entry<String, String>> get() = error("bad map")
        }
        assertThrows(IllegalStateException::class.java) {
            instance.recordCompletedSpan("bad", 1, 2, attributes = throwingAttributes)
        }
        repeat(MAX_BUFFERED_SPAN_CALLS) {
            assertTrue(instance.recordCompletedSpan("span-$it", 1, 2))
        }
        instance.drainCompletedSpans(target)
        assertEquals(MAX_BUFFERED_SPAN_CALLS, target.calls.size)
    }

    @Test
    fun `a throw while buffering an experiment does not stop later calls buffering`() {
        val throwingExperiment = object : TrackedExperiment {
            override val id: String get() = error("bad id")
            override val variant: String? = null
            override val startedAtMs: Long? = null
        }
        assertThrows(IllegalStateException::class.java) {
            instance.trackExperiments(listOf(throwingExperiment))
        }
        instance.trackExperiment("exp1", startedAtMs = 1L)
        drainExperiments()

        assertEquals(
            listOf(ExperimentApiCall.Track(listOf(TrackedData.experiment("exp1", 1L, null)))),
            replayed.single(),
        )
    }

    @Test
    fun `a replayed call that throws does not stop the others replaying`() {
        instance.recordCompletedSpan("first", 1, 2)
        instance.recordCompletedSpan("second", 3, 4)
        var throwNext = true
        target.onRecordCompletedSpan = {
            if (throwNext) {
                throwNext = false
                error("target failed")
            }
        }
        instance.drainCompletedSpans(target)

        assertEquals(listOf("first:1-2", "second:3-4"), target.calls)
        assertSdkErrorReported()
    }

    @Test
    fun `a replayed experiment batch that throws is reported`() {
        instance.trackExperiment("exp1", startedAtMs = 1L)
        instance.drainExperimentCalls(target) { error("replay failed") }
        instance.trackExperiment("exp2", startedAtMs = 2L)
        assertEquals(listOf("track_experiments:exp2"), target.calls)
        assertSdkErrorReported()
    }

    @Test
    fun `calls that cannot be buffered are dropped with a log`() {
        instance.addBreadcrumb("crumb")
        instance.logMessage("msg")
        assertEquals(
            "Embrace SDK is not initialized yet, cannot add_breadcrumb.",
            errorHandler.warningMessages.single().msg,
        )
        assertTrue(target.calls.isEmpty())
    }

    @Test
    fun `user session listeners are buffered without duplicates and registered when drained`() {
        val first = UserSessionListener {}
        val second = UserSessionListener {}
        val removed = UserSessionListener {}
        instance.addUserSessionListener(first)
        instance.addUserSessionListener(removed)
        instance.addUserSessionListener(second)
        instance.addUserSessionListener(first)
        instance.removeUserSessionListener(removed)
        assertTrue(target.calls.isEmpty())

        instance.drainUserSessionListeners(target)
        assertEquals(listOf<Any>("add_listener" to first, "add_listener" to second), target.calls)
    }

    @Test
    fun `user session listener calls after draining are forwarded`() {
        val listener = UserSessionListener {}
        instance.drainUserSessionListeners(target)
        instance.addUserSessionListener(listener)
        instance.removeUserSessionListener(listener)
        assertEquals(listOf<Any>("add_listener" to listener, "remove_listener" to listener), target.calls)
    }

    @Test
    fun `user session event listener removals are buffered in order with adds and replayed when drained`() {
        val added = UserSessionListener {}
        val removed = UserSessionEventListener {}
        instance.removeUserSessionEventListener(removed)
        instance.addUserSessionListener(added)
        instance.removeUserSessionEventListener(removed)
        assertTrue(target.calls.isEmpty())

        instance.drainUserSessionListeners(target)
        assertEquals(listOf<Any>("remove_event_listener" to removed, "add_listener" to added), target.calls)

        instance.removeUserSessionEventListener(removed)
        assertEquals("remove_event_listener" to removed, target.calls.last())
    }

    @Test
    fun `user session listener calls are dropped after close`() {
        instance.addUserSessionListener {}
        instance.close()
        instance.addUserSessionListener {}
        instance.drainUserSessionListeners(target)
        assertTrue(target.calls.isEmpty())
    }

    @Test
    fun `only the last user identifier set, including null, is applied when drained and later sets are forwarded`() {
        instance.userIdentifier = "first"
        instance.userIdentifier = null
        assertNull(instance.userIdentifier)
        assertTrue(target.calls.isEmpty())

        instance.drainUserIdentifier(target)
        assertEquals(listOf<Any>("set_user_identifier:null"), target.calls)

        instance.userIdentifier = "later"
        assertEquals("later", instance.userIdentifier)
        assertEquals(listOf<Any>("set_user_identifier:null", "set_user_identifier:later"), target.calls)
    }

    private fun assertSdkErrorReported() {
        assertEquals(
            listOf(SdkErrorType.PublicApiFail.toString()),
            errorHandler.sdkErrorMessages.map { it.msg },
        )
    }

    private fun drainExperiments() {
        instance.drainExperimentCalls(target) { replayed.add(it) }
    }

    private class CapturingSpanDsl : SpanDsl {
        val attributes = mutableMapOf<String, Any>()
        val events = mutableListOf<Triple<String, Long, Map<String, Any>>>()
        val links = mutableListOf<io.embrace.android.embracesdk.context.SpanContext>()

        override fun setAttribute(key: String, value: Any): Boolean {
            attributes[key] = value
            return true
        }

        override fun addLink(
            linkedSpanContext: io.embrace.android.embracesdk.context.SpanContext,
            attributes: Map<String, Any>,
        ): Boolean = links.add(linkedSpanContext)

        override fun addEvent(name: String, timestampMs: Long?, attributes: Map<String, Any>): Boolean =
            events.add(Triple(name, checkNotNull(timestampMs), attributes.toMap()))

        override fun recordException(exception: Throwable, attributes: Map<String, Any>): Boolean =
            error("recordException is replayed as addEvent")
    }

    private class RecordingSdkApi : SdkApi by NoopSdkInstance(FakeClock(), FakeErrorHandler(), "") {
        val calls = mutableListOf<Any>()
        var recordResult = true
        var onRecordCompletedSpan: () -> Unit = {}
        val spans = mutableListOf<CapturingSpanDsl>()

        override fun recordCompletedSpan(
            name: String,
            startTimeMs: Long,
            endTimeMs: Long,
            errorCode: ErrorCode?,
            parent: io.embrace.android.embracesdk.context.SpanContext?,
            action: (SpanDsl.() -> Unit)?,
        ): Boolean {
            calls.add("$name:$startTimeMs-$endTimeMs")
            spans.add(CapturingSpanDsl().apply { action?.invoke(this) })
            onRecordCompletedSpan()
            return recordResult
        }

        override fun trackExperiments(experiments: List<TrackedExperiment>) {
            calls.add("track_experiments:${experiments.joinToString { it.id }}")
        }

        override fun untrackExperiments(ids: List<String>, endedAtMs: Long?) {
            calls.add("untrack_experiments:${ids.joinToString()}@$endedAtMs")
        }

        override fun trackFeatureFlags(flags: List<TrackedFeatureFlag>) {
            calls.add("track_feature_flags:${flags.joinToString { it.id }}")
        }

        override fun untrackFeatureFlags(ids: List<String>, endedAtMs: Long?) {
            calls.add("untrack_feature_flags:${ids.joinToString()}@$endedAtMs")
        }

        @Deprecated("Register in Embrace.start(context) { userSession { addListener(listener) } } instead.")
        override fun addUserSessionListener(listener: UserSessionListener) {
            calls.add("add_listener" to listener)
        }

        @Deprecated("Use removeUserSessionEventListener() with a UserSessionEventListener instead.")
        override fun removeUserSessionListener(listener: UserSessionListener) {
            calls.add("remove_listener" to listener)
        }

        override fun removeUserSessionEventListener(listener: UserSessionEventListener) {
            calls.add("remove_event_listener" to listener)
        }

        override var userIdentifier: String? = null
            set(value) {
                field = value
                calls.add("set_user_identifier:$value")
            }
    }

    private companion object {
        private const val MAX_BUFFERED_SPAN_CALLS = 1000
        private const val MAX_BUFFERED_EXPERIMENT_ENTRIES = ExperimentConfig.MAX_COUNT_LIMIT
    }
}
