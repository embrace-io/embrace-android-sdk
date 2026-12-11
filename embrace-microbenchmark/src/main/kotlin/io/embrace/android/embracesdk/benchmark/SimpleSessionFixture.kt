package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.SpanService
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.Link
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.utils.UuidSourceImpl
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import kotlin.random.Random

/**
 * One session's worth of telemetry, in the form each persistence mode needs to serialize it.
 *
 * [completedSpanCount] sets how much work the session did, which is the main thing that decides
 * how big it is once persisted. [attributesPerSpan] sets how much each of those spans carries.
 * [useKotlinSdk] selects the opentelemetry-kotlin implementation that records the spans.
 *
 * The fixture is identical on every run, so that its compressed size is too. Time is frozen, session
 * IDs come from a seeded source, and the IDs the OTel SDK and process generate randomly are replaced
 * with seeded values of the same length, so that they still compress like random IDs. Spans are put
 * back in the order they were created, as the repository flushes them in no particular order.
 */
internal class SimpleSessionFixture(
    private val completedSpanCount: Int = COMPLETED_SPAN_COUNT,
    private val attributesPerSpan: Int = ATTRIBUTES_PER_SPAN,
    private val useKotlinSdk: Boolean = false,
) {
    val completedSpans: List<Span>
    val sessionSpan: Span
    val spanSnapshots: List<Span>

    val resource: EnvelopeResource = EnvelopeResource(
        appVersion = "3.14.2",
        appFramework = AppFramework.Native,
        buildId = "5b3a1c9e-2f4d-4f7a-9c1b-8d6e0f2a7b41",
        appEcosystemId = "io.embrace.exampleapp",
        buildType = "release",
        buildFlavor = "production",
        environment = "prod",
        bundleVersion = "4821",
        sdkVersion = "8.0.0",
        sdkSimpleVersion = 800,
        deviceManufacturer = "Google",
        deviceModel = "Pixel 8a",
        deviceArchitecture = "arm64-v8a",
        jailbroken = false,
        diskTotalCapacity = 128_000_000_000L,
        osType = "linux",
        osName = "android",
        osVersion = "15",
        osCode = "35",
        screenResolution = "1080x2400",
        numCores = 8,
        deviceSocModel = "Tensor G3",
    )

    val metadata: EnvelopeMetadata = EnvelopeMetadata(
        userId = "8f14e45fceea167a5a36dedd4bea2543",
        timezoneDescription = "Europe/London",
        locale = "en_GB",
    )

    val directory: SessionPartDirectory = SessionPartDirectory(
        timestamp = FIXTURE_TIME_MS,
        uuid = "9d1e7c22-0f5b-4a63-8c2e-6b7d4f1a0e35",
        userSessionId = "4f3c9a7d0b8e5f2a4c116c9b1f2ec1d3",
        sessionPartId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
    )
    val envelopeVersion: String = "0.1.0"
    val envelopeType: String = "spans"

    val envelope: Envelope<SessionPartPayload>

    private val idRandom = Random(SPAN_ID_SEED)
    private val seededIds = HashMap<String, String>()

    init {
        val harness = TelemetryDestinationHarness(
            useKotlinSdk = useKotlinSdk,
            clock = Clock { FIXTURE_TIME_MS },
            uuidSource = UuidSourceImpl(Random(SESSION_ID_SEED)),
        )
        val spanService = harness.createUncappedSpanService()

        repeat(completedSpanCount) { index ->
            spanService.newSpan("completed-work-$index").apply {
                start()
                populate(index)
                stop()
            }
        }

        val inFlight = (0 until IN_FLIGHT_SPAN_COUNT).map { index ->
            spanService.newSpan("in-flight-work-$index").apply {
                start()
                populate(index)
            }
        }
        val snapshots = inFlight.mapNotNull(EmbraceSdkSpan::snapshot)

        val sessionPartSpanId = checkNotNull(harness.currentSessionPartSpan.current()?.spanId) {
            "no session part span to end"
        }

        // the session span is exported as it stops, so it arrives in the flushed batch like any other
        val flushed = harness.currentSessionPartSpan.endSession(startNewSession = false)
        val flushedSessionSpan = checkNotNull(flushed.singleOrNull { it.spanId == sessionPartSpanId }) {
            "session span missing from the flushed spans"
        }
        val completed = flushed.filterNot { it.spanId == sessionPartSpanId }
            .sortedBy { checkNotNull(it.name).substringAfterLast('-').toInt() }

        sessionSpan = flushedSessionSpan.withSeededIds()
        completedSpans = completed.map { it.withSeededIds() }
        spanSnapshots = snapshots.map { it.withSeededIds() }

        check(spanSnapshots.size == IN_FLIGHT_SPAN_COUNT) {
            "expected $IN_FLIGHT_SPAN_COUNT in-flight spans but snapshotted ${spanSnapshots.size}"
        }
        check(completedSpans.size == completedSpanCount) {
            "expected $completedSpanCount completed spans but got ${completedSpans.size}"
        }

        envelope = Envelope(
            resource = resource,
            metadata = metadata,
            version = envelopeVersion,
            type = envelopeType,
            data = SessionPartPayload(
                spans = completedSpans + sessionSpan,
                spanSnapshots = spanSnapshots,
            ),
        )
    }

    private fun Span.withSeededIds(): Span = copy(
        traceId = seededId(traceId),
        spanId = seededId(spanId),
        parentSpanId = seededId(parentSpanId),
        attributes = attributes?.map { it.withSeededProcessIdentifier() },
        links = links?.map { it.withSeededIds() },
    )

    private fun Link.withSeededIds(): Link = copy(
        traceId = seededId(traceId),
        spanId = seededId(spanId),
        attributes = attributes?.map { it.withSeededProcessIdentifier() },
    )

    private fun Attribute.withSeededProcessIdentifier(): Attribute =
        if (key == EmbSessionAttributes.EMB_PROCESS_IDENTIFIER) copy(data = seededId(data)) else this

    /**
     * Swaps a randomly generated hex ID for a seeded one of the same length, the same ID always getting the
     * same replacement. An all-zero ID marks an absent parent and is kept.
     */
    private fun seededId(id: String?): String? = when {
        id == null || id.all { it == '0' } -> id
        else -> seededIds.getOrPut(id) {
            buildString(id.length) { repeat(id.length) { append(HEX_DIGITS[idRandom.nextInt(HEX_DIGITS.length)]) } }
        }
    }

    private fun SpanService.newSpan(name: String): EmbraceSdkSpan = createSpan(name = name).also {
        check(it !== NoopEmbraceSdkSpan) { "hit the per-session span cap" }
    }

    private fun EmbraceSdkSpan.populate(index: Int) {
        repeat(attributesPerSpan) { attribute ->
            setAttribute("work.attribute.$attribute", "work-attribute-value-$index-$attribute")
        }
        addEvent(
            name = "work-progressed-$index",
            timestampMs = null,
            attributes = mapOf("work.step" to index.toString()),
        )
    }

    private companion object {
        const val COMPLETED_SPAN_COUNT = 10
        const val IN_FLIGHT_SPAN_COUNT = 2
        const val ATTRIBUTES_PER_SPAN = 5
        const val FIXTURE_TIME_MS = 1_726_739_283_136L
        const val SESSION_ID_SEED = 1L
        const val SPAN_ID_SEED = 2L
        const val HEX_DIGITS = "0123456789abcdef"
    }
}
