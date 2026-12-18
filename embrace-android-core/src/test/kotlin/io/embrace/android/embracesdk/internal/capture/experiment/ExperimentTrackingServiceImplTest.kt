package io.embrace.android.embracesdk.internal.capture.experiment

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.ExperimentConfig
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@OptIn(ExperimentalSemconv::class)
internal class ExperimentTrackingServiceImplTest {

    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var destination: FakeTelemetryDestination
    private lateinit var service: ExperimentTrackingService

    @Before
    fun setUp() {
        telemetryService = FakeInternalTelemetryService()
        destination = FakeTelemetryDestination()
        service = ExperimentTrackingServiceImpl(
            configService = FakeConfigService(),
            telemetryService = telemetryService,
            telemetryDestination = destination,
        )
    }

    @Test
    fun `first track is reflected in getRecords`() {
        service.track(
            listOf(TrackedData.experiment(id = "id1", variant = "v1", startTimeMs = 100L)),
        )
        service.assertRecordState("e:id1:v1:100")

        // repeated reads without a mutation return the same cached instance
        assertSame(service.getRecords(), service.getRecords())
    }

    @Test
    fun `re-tracking a known id with a different variant is dropped`() {
        service.track(
            listOf(
                TrackedData.experiment(id = "id1", variant = "v1", startTimeMs = 100L),
                TrackedData.featureFlag(id = "flag1", variant = "on", startTimeMs = 100L),
            ),
        )

        val records = service.getRecords()
        service.track(
            listOf(
                TrackedData.experiment(id = "id1", variant = "v2", startTimeMs = 200L),
                TrackedData.featureFlag(id = "flag1", variant = "off", startTimeMs = 200L),
            ),
        )
        service.assertRecordState("e:id1:v1:100;f:flag1:on:100")

        // the dropped call does not invalidate the cached serialization or write the attribute again
        assertSame(records, service.getRecords())
        assertEquals(1, experimentAttributeWriteCount())
    }

    @Test
    fun `untrack closes a record in place without disturbing insertion order`() {
        service.track(
            listOf(TrackedData.experiment(id = "a", variant = null, startTimeMs = 100L)),
        )
        service.track(
            listOf(TrackedData.experiment(id = "b", variant = null, startTimeMs = 200L)),
        )
        service.assertRecordState("e:a::100;e:b::200")

        service.untrack(ExperimentKind.Experiment, listOf("a"), 300L)
        service.assertRecordState("e:a::100:300;e:b::200")
    }

    @Test
    fun `calls to untrack an id not previously tracked with that kind has no effect`() {
        service.track(
            listOf(TrackedData.experiment(id = "id1", variant = null, startTimeMs = 100L)),
        )

        val records = service.getRecords()
        service.untrack(ExperimentKind.Experiment, listOf("unknown"), 200L)
        service.untrack(ExperimentKind.FeatureFlag, listOf("id1"), 200L)
        service.assertRecordState("e:id1::100")

        // the dropped calls do not invalidate the cached serialization or write the attribute again
        assertSame(records, service.getRecords())
        assertEquals(1, experimentAttributeWriteCount())
    }

    @Test
    fun `untracking an already-ended experiment has no effect`() {
        service.track(
            listOf(TrackedData.experiment(id = "id1", variant = null, startTimeMs = 100L)),
        )
        service.untrack(ExperimentKind.Experiment, listOf("id1"), 200L)
        service.untrack(ExperimentKind.Experiment, listOf("id1"), 300L)
        service.assertRecordState("e:id1::100:200")
    }

    @Test
    fun `untrack closes a feature flag record`() {
        service.track(
            listOf(
                TrackedData.featureFlag(id = "flag1", variant = null, startTimeMs = 100L),
                TrackedData.featureFlag(id = "flag2", variant = "on", startTimeMs = 100L),
            ),
        )
        service.untrack(ExperimentKind.FeatureFlag, listOf("flag1", "flag2"), 200L)
        service.assertRecordState("f:flag1::100:200;f:flag2:on:100:200")
    }

    @Test
    fun `an experiment and a feature flag sharing an id are two independent records`() {
        service.track(
            listOf(TrackedData.experiment(id = "id1", variant = null, startTimeMs = 100L)),
        )
        service.track(
            listOf(TrackedData.featureFlag(id = "id1", variant = "on", startTimeMs = 150L)),
        )
        service.assertRecordState("e:id1::100;f:id1:on:150")

        // untrack matches on kind as well as id, so only the feature flag record is closed
        service.untrack(ExperimentKind.FeatureFlag, listOf("id1"), 200L)
        service.assertRecordState("e:id1::100;f:id1:on:150:200")
    }

    @Test
    fun `a bulk call applies all entries in order with a single attribute write`() {
        service.track(
            listOf(
                TrackedData.experiment(id = "id1", variant = null, startTimeMs = 100L),
                TrackedData.experiment(id = "id2", variant = null, startTimeMs = 200L),
                TrackedData.experiment(id = "id3", variant = null, startTimeMs = 300L),
            ),
        )
        service.assertRecordState("e:id1::100;e:id2::200;e:id3::300")
        assertEquals(1, experimentAttributeWriteCount())
    }

    @Test
    fun `invalid entries in a bulk call are dropped while valid entries are applied`() {
        service.track(
            listOf(
                TrackedData.experiment(id = "id1", variant = null, startTimeMs = 100L),
                TrackedData.experiment(id = "", variant = null, startTimeMs = 200L),
                TrackedData.experiment(id = "id2", variant = null, startTimeMs = 300L),
            ),
        )
        service.assertRecordState("e:id1::100;e:id2::300")
    }

    @Test
    fun `an id that is empty after stripping is dropped without creating a record`() {
        service.track(
            listOf(
                TrackedData.experiment(id = "", variant = null, startTimeMs = 100L),
                TrackedData.experiment(id = " \t\r\n ", variant = null, startTimeMs = 200L),
            ),
        )
        service.assertRecordState(null)
    }

    @Test
    fun `ids and variants are stripped of ascii whitespace before validation, identity, and serialization`() {
        val service = serviceWithConfig(ExperimentConfig(maxIdLength = { 3 }))
        service.track(
            listOf(TrackedData.experiment(id = " \t\na:b \r", variant = "\u000B v1 \u000C", startTimeMs = 100L)),
        )
        service.track(
            listOf(TrackedData.featureFlag(id = " f;1\n", variant = "\ton ", startTimeMs = 100L)),
        )
        // the stripped id "a:b" passes the 3-char limit, is stored unescaped, and is escaped only at serialization
        service.assertRecordState("e:a%3Ab:v1:100;f:f%3B1:on:100")

        // untrack matches on the stripped id
        service.untrack(ExperimentKind.Experiment, listOf("a:b "), 200L)
        service.untrack(ExperimentKind.FeatureFlag, listOf(" f;1"), 200L)
        service.assertRecordState("e:a%3Ab:v1:100:200;f:f%3B1:on:100:200")
    }

    @Test
    fun `characters outside the six ascii whitespace code points are not stripped`() {
        service.track(
            listOf(
                TrackedData.experiment(id = "\u00A0", variant = null, startTimeMs = 100L),
                TrackedData.experiment(id = "\u001Fid\u0085", variant = "\u3000", startTimeMs = 200L),
            ),
        )
        service.assertRecordState("e:\u00A0::100;e:\u001Fid\u0085:\u3000:200")
    }

    @Test
    fun `null, empty, and whitespace-only variants are identical and absent in the output`() {
        service.track(
            listOf(
                TrackedData.experiment(id = "id1", variant = null, startTimeMs = 100L),
                TrackedData.experiment(id = "id2", variant = "", startTimeMs = 100L),
                TrackedData.experiment(id = "id3", variant = " ", startTimeMs = 100L),
                TrackedData.experiment(id = "id4", variant = "\t\r\n", startTimeMs = 100L),
                TrackedData.featureFlag(id = "flag1", variant = null, startTimeMs = 100L),
                TrackedData.featureFlag(id = "flag2", variant = "", startTimeMs = 100L),
                TrackedData.featureFlag(id = "flag3", variant = " \t", startTimeMs = 100L),
            ),
        )
        service.assertRecordState("e:id1::100;e:id2::100;e:id3::100;e:id4::100;f:flag1::100;f:flag2::100;f:flag3::100")
    }

    @Test
    fun `an id longer than the max length is dropped silently`() {
        val service = serviceWithConfig(ExperimentConfig(maxIdLength = { 5 }))
        service.track(
            listOf(TrackedData.experiment(id = "123456", variant = null, startTimeMs = 100L)),
        )
        service.assertRecordState(null)
    }

    @Test
    fun `a variant longer than the max length is dropped silently`() {
        val service = serviceWithConfig(ExperimentConfig(maxVariantLength = { 5 }))
        service.track(
            listOf(
                TrackedData.experiment(id = "id1", variant = "123456", startTimeMs = 100L),
                TrackedData.featureFlag(id = "flag1", variant = "123456", startTimeMs = 100L),
            ),
        )
        service.assertRecordState(null)
    }

    @Test
    fun `tracking a new id is dropped once the record cap is reached`() {
        val service = serviceWithConfig(ExperimentConfig(maxCount = { 2 }))
        service.track(
            listOf(
                TrackedData.experiment(id = "id1", variant = null, startTimeMs = 100L),
                TrackedData.experiment(id = "id2", variant = null, startTimeMs = 200L),
            ),
        )
        service.track(
            listOf(TrackedData.experiment(id = "id3", variant = null, startTimeMs = 300L)),
        )
        service.assertRecordState("e:id1::100;e:id2::200")
        assertEquals(listOf("experiments" to AppliedLimitType.Drop), telemetryService.appliedLimits)
    }

    @Test
    fun `untracking does not free a slot because ended records count against the cap`() {
        val service = serviceWithConfig(ExperimentConfig(maxCount = { 2 }))
        service.track(
            listOf(
                TrackedData.experiment(id = "id1", variant = null, startTimeMs = 100L),
                TrackedData.experiment(id = "id2", variant = null, startTimeMs = 200L),
            ),
        )
        service.untrack(ExperimentKind.Experiment, listOf("id1"), 150L)
        service.track(
            listOf(TrackedData.experiment(id = "id3", variant = null, startTimeMs = 300L)),
        )
        service.assertRecordState("e:id1::100:150;e:id2::200")
        assertEquals(listOf("experiments" to AppliedLimitType.Drop), telemetryService.appliedLimits)
    }

    @Test
    fun `re-tracking a known id and untracking are never blocked by being at the cap`() {
        val service = serviceWithConfig(ExperimentConfig(maxCount = { 2 }))
        service.track(
            listOf(
                TrackedData.experiment(id = "id1", variant = "v1", startTimeMs = 100L),
                TrackedData.experiment(id = "id2", variant = null, startTimeMs = 200L),
            ),
        )
        // re-tracking a known id while at the cap is a no-op, not a drop
        service.track(
            listOf(TrackedData.experiment(id = "id1", variant = "v2", startTimeMs = 999L)),
        )
        service.assertRecordState("e:id1:v1:100;e:id2::200")

        // untracking while at the cap is never blocked
        service.untrack(ExperimentKind.Experiment, listOf("id1"), 300L)
        service.assertRecordState("e:id1:v1:100:300;e:id2::200")
        assertTrue(telemetryService.appliedLimits.none { it.first == "experiments" })
    }

    @Test
    fun `getRecords is null when nothing has ever been tracked`() {
        service.assertRecordState(null)
    }

    @Test
    fun `making multiple calls in bulk results in one attribute write`() {
        service.bulkModify(
            listOf(
                ExperimentApiCall.Track(
                    listOf(
                        TrackedData.experiment(id = "a", variant = null, startTimeMs = 100L),
                        TrackedData.experiment(id = "b", variant = null, startTimeMs = 200L),
                    ),
                ),
                ExperimentApiCall.Untrack(ExperimentKind.Experiment, listOf("a"), 300L),
                ExperimentApiCall.Track(
                    listOf(TrackedData.featureFlag(id = "f", variant = "on", startTimeMs = 150L)),
                ),
                ExperimentApiCall.Untrack(ExperimentKind.FeatureFlag, listOf("f"), 400L),
            ),
        )
        service.assertRecordState("e:a::100:300;e:b::200;f:f:on:150:400")
        assertEquals(1, experimentAttributeWriteCount())
    }

    @Test
    fun `concurrent calls leave emb experiments matching the records`() {
        assertConcurrentCallKeepsAttributeCurrent("e:exp1:a:100;e:exp2:b:200") {
            track(listOf(TrackedData.experiment(id = "exp2", variant = "b", startTimeMs = 200L)))
        }
        assertConcurrentCallKeepsAttributeCurrent("e:exp1:a:100:300") {
            untrack(ExperimentKind.Experiment, listOf("exp1"), 300L)
        }
        assertConcurrentCallKeepsAttributeCurrent("e:exp1:a:100:300;e:exp2:b:200") {
            bulkModify(
                listOf(
                    ExperimentApiCall.Track(listOf(TrackedData.experiment(id = "exp2", variant = "b", startTimeMs = 200L))),
                    ExperimentApiCall.Untrack(ExperimentKind.Experiment, listOf("exp1"), 300L),
                ),
            )
        }
    }

    @Test
    fun `bulk calls dedupes and invokes methods in the expected order`() {
        val replayed = serviceWithConfig(ExperimentConfig())
        val events = listOf(
            // untracking before tracking is dropped, as it would be live
            ExperimentApiCall.Untrack(ExperimentKind.Experiment, listOf("id1"), 50L),
            ExperimentApiCall.Track(
                listOf(TrackedData.experiment(id = "id1", variant = "v1", startTimeMs = 100L)),
            ),
            ExperimentApiCall.Track(
                listOf(TrackedData.experiment(id = "id1", variant = "v2", startTimeMs = 200L)),
            ),
            ExperimentApiCall.Untrack(ExperimentKind.Experiment, listOf("id1"), 300L),
            ExperimentApiCall.Untrack(ExperimentKind.Experiment, listOf("id1"), 250L),
        )
        replayed.bulkModify(events)

        events.forEach { event ->
            when (event) {
                is ExperimentApiCall.Track -> service.track(event.data)
                is ExperimentApiCall.Untrack -> service.untrack(event.kind, event.ids, event.endTimeMs)
            }
        }

        assertEquals("e:id1:v1:100:300", replayed.getRecords())
        assertEquals(service.getRecords(), replayed.getRecords())
    }

    @Test
    fun `bulk calls validates and enforces limits`() {
        val service = serviceWithConfig(ExperimentConfig(maxCount = { 2 }))
        service.bulkModify(
            listOf(
                ExperimentApiCall.Track(
                    listOf(
                        TrackedData.experiment(id = "id1", variant = null, startTimeMs = 100L),
                        TrackedData.experiment(id = "", variant = null, startTimeMs = 150L),
                        TrackedData.experiment(id = "id2", variant = null, startTimeMs = 200L),
                        TrackedData.experiment(id = "id3", variant = null, startTimeMs = 300L),
                    ),
                ),
            ),
        )
        service.assertRecordState("e:id1::100;e:id2::200")
        assertEquals(listOf("experiments" to AppliedLimitType.Drop), telemetryService.appliedLimits)
    }

    @Test
    fun `bulk calls only updates experiments attributes if one of the calls actually changed something`() {
        service.bulkModify(emptyList())
        service.bulkModify(
            listOf(
                ExperimentApiCall.Track(
                    listOf(TrackedData.experiment(id = " ", variant = null, startTimeMs = 100L)),
                ),
                ExperimentApiCall.Untrack(ExperimentKind.Experiment, listOf("unknown"), 200L),
            ),
        )
        service.assertRecordState(null)
        assertEquals(0, experimentAttributeWriteCount())
    }

    @Test
    fun `serialization order follows tracking order irrespective of kind`() {
        service.track(
            listOf(TrackedData.experiment(id = "id1", variant = null, startTimeMs = 100L)),
        )
        service.track(
            listOf(TrackedData.featureFlag(id = "id2", variant = null, startTimeMs = 200L)),
        )
        service.track(
            listOf(TrackedData.experiment(id = "id3", variant = null, startTimeMs = 300L)),
        )
        service.assertRecordState("e:id1::100;f:id2::200;e:id3::300")
    }

    private fun serviceWithConfig(cfg: ExperimentConfig): ExperimentTrackingService =
        ExperimentTrackingServiceImpl(
            configService = FakeConfigService(config = EmbraceConfig(experiment = { cfg })),
            telemetryService = telemetryService,
            telemetryDestination = destination,
        )

    /**
     * Tracks exp1 on one thread and pauses its attribute write, runs [secondCall] on another thread until it has either
     * finished or is waiting behind the paused write, then releases the first write and checks the attribute.
     */
    private fun assertConcurrentCallKeepsAttributeCurrent(
        expected: String,
        secondCall: ExperimentTrackingService.() -> Unit,
    ) {
        val sink = FakeTelemetryDestination()
        val firstWriteEntered = CountDownLatch(1)
        val releaseFirstWrite = CountDownLatch(1)
        val firstWriteReleased = AtomicBoolean(false)
        val experimentWrites = AtomicInteger(0)
        val pausingDestination = object : TelemetryDestination by sink {
            override fun addSessionPartAttribute(key: String, value: Any) {
                if (key == EmbCommonAttributes.EMB_EXPERIMENTS && experimentWrites.incrementAndGet() == 1) {
                    firstWriteEntered.countDown()
                    firstWriteReleased.set(releaseFirstWrite.await(30, TimeUnit.SECONDS))
                }
                sink.addSessionPartAttribute(key, value)
            }
        }
        val concurrentService = ExperimentTrackingServiceImpl(
            configService = FakeConfigService(),
            telemetryService = telemetryService,
            telemetryDestination = pausingDestination,
        )

        val first = thread {
            concurrentService.track(listOf(TrackedData.experiment(id = "exp1", variant = "a", startTimeMs = 100L)))
        }
        var second: Thread? = null
        try {
            assertTrue(firstWriteEntered.await(5, TimeUnit.SECONDS))
            // reading the records does not wait on a write in progress
            val readDuringWrite = AtomicReference<String?>()
            val reader = thread { readDuringWrite.set(concurrentService.getRecords()) }
            reader.join(1_000L)
            assertFalse(reader.isAlive)
            assertEquals("e:exp1:a:100", readDuringWrite.get())

            val started = thread { concurrentService.secondCall() }
            second = started
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (started.state !in setOf(Thread.State.TERMINATED, Thread.State.BLOCKED, Thread.State.WAITING) &&
                System.nanoTime() < deadline
            ) {
                Thread.sleep(1)
            }
            assertTrue(started.state in setOf(Thread.State.TERMINATED, Thread.State.BLOCKED, Thread.State.WAITING))
        } finally {
            releaseFirstWrite.countDown()
            first.join(5_000L)
            second?.join(5_000L)
        }
        assertFalse(first.isAlive)
        assertFalse(checkNotNull(second).isAlive)
        assertTrue(firstWriteReleased.get())

        assertEquals(expected, concurrentService.getRecords())
        assertEquals(expected, sink.attributes[EmbCommonAttributes.EMB_EXPERIMENTS])
    }

    private fun experimentAttributeWriteCount(): Int =
        destination.sessionPartAttributeWrites.count { it.first == EmbCommonAttributes.EMB_EXPERIMENTS }

    private fun ExperimentTrackingService.assertRecordState(expected: String?) {
        assertEquals(expected, getRecords())
        if (expected == null) {
            assertFalse(destination.attributes.containsKey(EmbCommonAttributes.EMB_EXPERIMENTS))
        } else {
            assertEquals(expected, destination.attributes[EmbCommonAttributes.EMB_EXPERIMENTS])
        }
    }
}
