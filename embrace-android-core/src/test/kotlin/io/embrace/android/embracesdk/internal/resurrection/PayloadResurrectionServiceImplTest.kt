package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.assertions.assertEmbraceSpanData
import io.embrace.android.embracesdk.assertions.findAttributeValue
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.assertions.getStartTime
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.concurrency.BlockableExecutorService
import io.embrace.android.embracesdk.fakes.FakeCachedLogEnvelopeStore
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeNativeCrashService
import io.embrace.android.embracesdk.fakes.FakePayloadStorageService
import io.embrace.android.embracesdk.fakes.FakeSchedulingService
import io.embrace.android.embracesdk.fakes.FakeSpanData.Companion.perfSpanSnapshot
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.fakeEmptyLogEnvelope
import io.embrace.android.embracesdk.fakes.fakeEnvelopeMetadata
import io.embrace.android.embracesdk.fakes.fakeEnvelopeResource
import io.embrace.android.embracesdk.fakes.fakeIncompleteSessionEnvelope
import io.embrace.android.embracesdk.fakes.fakeLaterEnvelopeMetadata
import io.embrace.android.embracesdk.fakes.fakeLaterEnvelopeResource
import io.embrace.android.embracesdk.fixtures.FAKE_SESSION_PART_ID
import io.embrace.android.embracesdk.fixtures.FAKE_SESSION_PART_ID_2
import io.embrace.android.embracesdk.fixtures.FAKE_USER_SESSION_ID
import io.embrace.android.embracesdk.fixtures.FAKE_USER_SESSION_ID_2
import io.embrace.android.embracesdk.fixtures.fakeCachedSessionStoredTelemetryMetadata
import io.embrace.android.embracesdk.fixtures.fakeSessionStoredTelemetryMetadata
import io.embrace.android.embracesdk.fixtures.fakeSessionStoredTelemetryMetadata2
import io.embrace.android.embracesdk.internal.arch.attrs.asPair
import io.embrace.android.embracesdk.internal.arch.attrs.isEmbraceAttributeName
import io.embrace.android.embracesdk.internal.arch.schema.AppTerminationCause
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType.Crash
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeResult
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeService
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeServiceImpl
import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollup
import io.embrace.android.embracesdk.internal.delivery.storage.PayloadStorageService
import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashService
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.spans.ThreadBlockageRollupRule
import io.embrace.android.embracesdk.internal.toEmbracePayload
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EmbUserSessionTerminationReasonValues
import io.embrace.android.embracesdk.spans.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

class PayloadResurrectionServiceImplTest {

    private lateinit var payloadStorageService: FakePayloadStorageService
    private lateinit var intakeExecutor: BlockableExecutorService
    private lateinit var schedulingService: FakeSchedulingService
    private lateinit var cacheStorageService: FakePayloadStorageService
    private lateinit var cachedLogEnvelopeStore: FakeCachedLogEnvelopeStore
    private lateinit var nativeCrashService: FakeNativeCrashService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var spanRollup: SpanRollup
    private lateinit var serializer: TestPlatformSerializer
    private lateinit var intakeService: IntakeServiceImpl
    private lateinit var resurrectionService: PayloadResurrectionServiceImpl

    @Before
    fun setUp() {
        payloadStorageService = FakePayloadStorageService()
        intakeExecutor = BlockableExecutorService(blockingMode = false)
        schedulingService = FakeSchedulingService()
        cacheStorageService = FakePayloadStorageService()
        cachedLogEnvelopeStore = FakeCachedLogEnvelopeStore()
        nativeCrashService = FakeNativeCrashService()
        errorHandler = FakeErrorHandler(false)
        spanRollup = SpanRollup(listOf(ThreadBlockageRollupRule(5)), errorHandler)
        serializer = TestPlatformSerializer()
        intakeService = IntakeServiceImpl(
            schedulingService,
            payloadStorageService,
            cacheStorageService,
            errorHandler,
            serializer,
            PriorityWorker(intakeExecutor),
            spanRollup,
        )
        resurrectionService = PayloadResurrectionServiceImpl(
            intakeService = intakeService,
            payloadStorageService = payloadStorageService,
            cacheStorageService = cacheStorageService,
            cachedLogEnvelopeStore = cachedLogEnvelopeStore,
            errorHandler = errorHandler,
            serializer = serializer,
        )
    }

    @Test
    fun `completion listeners fired after successful resurrection`() {
        var listenerCalled = false
        resurrectionService.addResurrectionCompleteListener { listenerCalled = true }
        resurrectInBackground()
        assertTrue(listenerCalled)
    }

    @Test
    fun `completion listeners fired after failed resurrection`() {
        var listenerCalled = false
        resurrectionService.addResurrectionCompleteListener { listenerCalled = true }
        cacheStorageService.addFakePayload(fakeCachedSessionStoredTelemetryMetadata)
        resurrectInBackground()
        assertTrue(listenerCalled)
    }

    @Test
    fun `if no previous cached session then send previous cached sessions should not send anything`() {
        resurrectInBackground()
        assertEquals(0, payloadStorageService.storedPayloadCount())
    }

    @Test
    fun `dead session resurrected and delivered`() {
        deadSessionEnvelope.resurrectPayload()
        val storedMetadata = payloadStorageService.storedPayloadMetadata().single()
        assertEquals(fakeCachedSessionStoredTelemetryMetadata.copy(complete = true), storedMetadata)
        assertEquals(0, cacheStorageService.storedPayloadCount())

        val sessionEnvelope = getStoredParts().single()
        val sessionPartSpan = checkNotNull(sessionEnvelope.getSessionPartSpan())
        val expectedStartTimeMs = deadSessionEnvelope.getStartTime()

        assertEmbraceSpanData(
            span = sessionPartSpan,
            expectedStartTimeMs = expectedStartTimeMs,
            expectedEndTimeMs = expectedStartTimeMs,
            expectedParentId = OtelIds.INVALID_SPAN_ID,
            expectedErrorCode = ErrorCode.Failure,
            expectedCustomAttributes = mapOf(
                EmbType.Ux.Session.asPair(),
                AppTerminationCause.Crash.asPair(),
            ),
        )
    }

    @Test
    fun `dead session ends when its snapshot was stored, after the last span activity in it`() {
        val startTimeMs = deadSessionEnvelope.getStartTime()
        val storedMs = startTimeMs + 30_000L
        val envelope = deadSessionEnvelope.copy(
            data = deadSessionEnvelope.data.copy(
                spans = listOf(
                    Span(endTimeNanos = (startTimeMs + 20_000L).millisToNanos()),
                ),
                spanSnapshots = deadSessionEnvelope.data.spanSnapshots?.plus(
                    Span(startTimeNanos = (startTimeMs + 10_000L).millisToNanos()),
                ),
            ),
        )
        envelope.resurrectPayload(metadata = sessionMetadata.copy(timestamp = storedMs))
        val sessionEnvelope = getStoredParts().single()
        assertEquals(storedMs, sessionEnvelope.getSessionPartSpan()?.endTimeNanos?.nanosToMillis())
    }

    @Test
    fun `all payloads from previous app launches are deleted after resurrection`() {
        cacheStorageService.addPayload(
            metadata = fakeCachedCrashEnvelopeMetadata,
            data = fakeEmptyLogEnvelope(),
        )
        assertEquals(1, cacheStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.deleteCount.get())
        resurrectInBackground()

        assertEquals(0, payloadStorageService.storedPayloadCount())
        assertEquals(1, cacheStorageService.deleteCount.get())
    }

    @Test
    fun `cached session is skipped if payloadStorageService has payload with same session id`() {
        // simulate a race where a complete session payload _and_ cached session payload are both on disk
        payloadStorageService.addPayload(
            metadata = fakeSessionStoredTelemetryMetadata,
            data = deadSessionEnvelope,
        )
        cacheStorageService.addPayload(
            metadata = sessionMetadata,
            data = deadSessionEnvelope,
        )
        assertEquals(1, payloadStorageService.storedPayloadCount())
        assertEquals(1, cacheStorageService.storedPayloadCount())

        resurrectInBackground()

        val stored = payloadStorageService.storedPayloadMetadata().single()
        assertEquals(fakeSessionStoredTelemetryMetadata, stored)
        assertEquals(0, cacheStorageService.storedPayloadCount())
    }

    @Test
    fun `duplicate session snapshots only send the most recent one`() {
        val earlierMeta = sessionMetadata.copy(
            timestamp = sessionMetadata.timestamp - 5_000L,
            uuid = "earlier-uuid",
        )
        val earlierEnvelope = fakeIncompleteSessionEnvelope(
            startMs = earlierMeta.timestamp,
        )
        cacheStorageService.addPayload(metadata = earlierMeta, data = earlierEnvelope)
        cacheStorageService.addPayload(metadata = sessionMetadata, data = deadSessionEnvelope)

        resurrectInBackground()

        val stored = payloadStorageService.storedPayloadMetadata().single()
        assertEquals(sessionMetadata.copy(complete = true), stored)
        assertEquals(0, cacheStorageService.storedPayloadCount())
    }

    @Test
    fun `dedupe does not affect unrelated sessions`() {
        payloadStorageService.addPayload(
            metadata = fakeSessionStoredTelemetryMetadata,
            data = deadSessionEnvelope,
        )
        cacheStorageService.addPayload(
            metadata = sessionMetadata,
            data = deadSessionEnvelope,
        )

        // Session B is only in the cache — should be resurrected normally.
        val sessionBMeta = fakeSessionStoredTelemetryMetadata2.copy(complete = false)
        val sessionBEnvelope = fakeIncompleteSessionEnvelope(
            userSessionId = "session-b",
            startMs = sessionBMeta.timestamp,
        )
        cacheStorageService.addPayload(metadata = sessionBMeta, data = sessionBEnvelope)

        resurrectInBackground()

        val storedKeys = payloadStorageService.storedPayloadMetadata()
            .map { it.userSessionId to it.sessionPartId }
            .toSet()
        assertEquals(
            setOf(
                FAKE_USER_SESSION_ID to FAKE_SESSION_PART_ID,
                FAKE_USER_SESSION_ID_2 to FAKE_SESSION_PART_ID_2,
            ),
            storedKeys,
        )
        assertEquals(2, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
    }

    @Test
    fun `snapshot will be delivered as failed span once resurrected`() {
        deadSessionEnvelope.resurrectPayload()

        val sentSession = getStoredParts().single()
        assertEquals(2, sentSession.data.spans?.size)
        assertEquals(0, sentSession.data.spanSnapshots?.size)

        val sessionPartSpan = checkNotNull(sentSession.getSessionPartSpan())
        val spanSnapshot =
            checkNotNull(
                deadSessionEnvelope.data.spanSnapshots?.filterNot { it.spanId == sessionPartSpan.spanId }
                    ?.single(),
            )
        val resurrectedSnapshot = sentSession.findSpansByName(checkNotNull(spanSnapshot.name)).single()

        assertEmbraceSpanData(
            span = resurrectedSnapshot,
            expectedStartTimeMs = checkNotNull(spanSnapshot.startTimeNanos?.nanosToMillis()),
            expectedEndTimeMs = checkNotNull(sessionPartSpan.endTimeNanos?.nanosToMillis()),
            expectedParentId = OtelIds.INVALID_SPAN_ID,
            expectedErrorCode = ErrorCode.Failure,
            expectedCustomAttributes = mapOf(
                EmbType.Performance.Default.asPair(),
            ),
        )
    }

    @Test
    fun `only the longest thread blockages in a dead session are delivered with samples`() {
        val startNanos = deadSessionEnvelope.getStartTime().millisToNanos()
        val (typeKey, typeValue) = EmbType.Performance.ThreadBlockage.asPair()
        val blockages = List(8) { index ->
            val blockageStart = startNanos + index * 1000L
            val blockageEnd = blockageStart + index + 1
            Span(
                spanId = "blockage-$index",
                name = "emb-thread-blockage",
                startTimeNanos = blockageStart,
                endTimeNanos = blockageEnd,
                events = listOf(SpanEvent("perf.thread_blockage_sample", blockageEnd)),
                attributes = listOf(Attribute(typeKey, typeValue), Attribute(EmbAnrAttributes.INTERVAL_CODE, "0")),
            )
        }
        deadSessionEnvelope.copy(data = deadSessionEnvelope.data.copy(spans = blockages)).resurrectPayload()

        val delivered = getStoredParts().single().findSpansByName("emb-thread-blockage")
        val expected = blockages.mapIndexed { index, span ->
            when {
                index >= 3 -> span
                else -> span.copy(
                    events = emptyList(),
                    attributes = listOf(Attribute(typeKey, typeValue), Attribute(EmbAnrAttributes.INTERVAL_CODE, "1")),
                )
            }
        }
        assertEquals(expected, delivered)
    }

    @Test
    fun `do not add failed span from a snapshot if a span with the same id is already in the payload`() {
        messedUpSessionEnvelope.resurrectPayload()

        with(getStoredParts().single()) {
            assertEquals(3, data.spans?.size)
            assertEquals(0, data.spanSnapshots?.size)
        }
    }

    @Test
    fun `crash ID is only added to session part span with matching session ID`() {
        nativeCrashService.addNativeCrashData(
            createNativeCrashData(
                nativeCrashId = "dead-session-native-crash",
                sessionPartId = deadSessionEnvelope.getSessionPartId(),
            ),
        )
        deadSessionEnvelope.resurrectPayload()

        val sessionPartSpan = getStoredParts().single().getSessionPartSpan()
        assertEquals("dead-session-native-crash", sessionPartSpan?.attributes?.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID))

        // clear snapshots before running second scenario
        payloadStorageService.clearStorage()
        nativeCrashService.addNativeCrashData(
            createNativeCrashData(
                nativeCrashId = "dead-session-native-crash",
                sessionPartId = "fake-id",
            ),
        )
        deadSessionEnvelope.resurrectPayload()

        val attributes =
            checkNotNull(getStoredParts().last().getSessionPartSpan()?.attributes)
        assertNull(attributes.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID))
    }

    @Test
    fun `final session part marker and termination reason stamped on a resurrected snapshot whose user session ended on restore`() {
        cacheStorageService.addPayload(metadata = sessionMetadata, data = deadSessionEnvelope)
        resurrectInBackground(
            restoreDecision = UserSessionRestoreDecision.Terminated(
                userSessionId = FAKE_USER_SESSION_ID,
                backgroundOnly = false,
                reason = EmbUserSessionTerminationReasonValues.INACTIVITY,
            ),
        )

        val attributes = checkNotNull(getStoredParts().single().getSessionPartSpan()?.attributes)
        assertEquals("1", attributes.findAttributeValue(EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART))
        assertEquals(
            EmbUserSessionTerminationReasonValues.INACTIVITY,
            attributes.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON),
        )
    }

    @Test
    fun `final session part marker and termination reason not stamped when no user session ended on restore`() {
        cacheStorageService.addPayload(metadata = sessionMetadata, data = deadSessionEnvelope)
        resurrectInBackground()

        val attributes = checkNotNull(getStoredParts().single().getSessionPartSpan()?.attributes)
        assertNull(attributes.findAttributeValue(EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART))
        assertNull(attributes.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON))
    }

    @Test
    fun `final session part marker and termination reason not stamped when the ended user session id does not match`() {
        cacheStorageService.addPayload(metadata = sessionMetadata, data = deadSessionEnvelope)
        resurrectInBackground(
            restoreDecision = UserSessionRestoreDecision.Terminated(
                userSessionId = FAKE_USER_SESSION_ID_2,
                backgroundOnly = false,
                reason = EmbUserSessionTerminationReasonValues.MAX_DURATION_REACHED,
            ),
        )

        val attributes = checkNotNull(getStoredParts().single().getSessionPartSpan()?.attributes)
        assertNull(attributes.findAttributeValue(EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART))
        assertNull(attributes.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON))
    }

    @Test
    fun `only the last session part of a terminated user session is marked`() {
        val earlierMeta = sessionMetadata.copy(
            uuid = sessionMetadata.uuid + "-earlier",
            sessionPartId = sessionMetadata.sessionPartId + "-earlier",
            timestamp = sessionMetadata.timestamp,
        )
        val laterMeta = sessionMetadata.copy(
            uuid = sessionMetadata.uuid + "-later",
            sessionPartId = sessionMetadata.sessionPartId + "-later",
            timestamp = sessionMetadata.timestamp + 1000L,
        )
        cacheStorageService.addPayload(
            metadata = earlierMeta,
            data = fakeIncompleteSessionEnvelope(userSessionId = "earlier-part"),
        )
        cacheStorageService.addPayload(
            metadata = laterMeta,
            data = fakeIncompleteSessionEnvelope(userSessionId = "later-part"),
        )
        resurrectInBackground(
            restoreDecision = UserSessionRestoreDecision.Terminated(
                userSessionId = FAKE_USER_SESSION_ID,
                backgroundOnly = false,
                reason = EmbUserSessionTerminationReasonValues.MAX_DURATION_REACHED,
            ),
        )

        val parts = getStoredParts().associateBy { it.getUserSessionId() }
        val laterAttrs = checkNotNull(parts.getValue("later-part").getSessionPartSpan()?.attributes)
        assertEquals("1", laterAttrs.findAttributeValue(EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART))
        assertEquals(
            EmbUserSessionTerminationReasonValues.MAX_DURATION_REACHED,
            laterAttrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON),
        )

        val earlierAttrs = checkNotNull(parts.getValue("earlier-part").getSessionPartSpan()?.attributes)
        assertNull(earlierAttrs.findAttributeValue(EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART))
        assertNull(earlierAttrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON))
    }

    @Test
    fun `background-only marker and termination reason stamped on a resurrected part of a terminated background-only session`() {
        cacheStorageService.addPayload(metadata = sessionMetadata, data = deadSessionEnvelope)
        resurrectInBackground(
            restoreDecision = UserSessionRestoreDecision.Terminated(
                userSessionId = FAKE_USER_SESSION_ID,
                backgroundOnly = true,
                reason = EmbUserSessionTerminationReasonValues.MAX_DURATION_REACHED,
            ),
        )

        val attributes = checkNotNull(getStoredParts().single().getSessionPartSpan()?.attributes)
        assertEquals("1", attributes.findAttributeValue(EmbSessionAttributes.EMB_IN_BACKGROUND_ONLY_SESSION))
    }

    @Test
    fun `background-only marker stamped on a resurrected part of a restored background-only session`() {
        cacheStorageService.addPayload(metadata = sessionMetadata, data = deadSessionEnvelope)
        resurrectInBackground(
            restoreDecision = UserSessionRestoreDecision.Restored(
                userSessionId = FAKE_USER_SESSION_ID,
                backgroundOnly = true,
            ),
        )

        val attributes = checkNotNull(getStoredParts().single().getSessionPartSpan()?.attributes)
        assertEquals("1", attributes.findAttributeValue(EmbSessionAttributes.EMB_IN_BACKGROUND_ONLY_SESSION))
        assertNull(attributes.findAttributeValue(EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART))
    }

    @Test
    fun `background-only marker not stamped when the restored session is not background-only`() {
        cacheStorageService.addPayload(metadata = sessionMetadata, data = deadSessionEnvelope)
        resurrectInBackground(
            restoreDecision = UserSessionRestoreDecision.Restored(
                userSessionId = FAKE_USER_SESSION_ID,
                backgroundOnly = false,
            ),
        )

        val attributes = checkNotNull(getStoredParts().single().getSessionPartSpan()?.attributes)
        assertNull(attributes.findAttributeValue(EmbSessionAttributes.EMB_IN_BACKGROUND_ONLY_SESSION))
    }

    @Test
    fun `background-only marker not stamped on a part that does not match the terminated session ID`() {
        cacheStorageService.addPayload(metadata = sessionMetadata, data = deadSessionEnvelope)
        resurrectInBackground(
            restoreDecision = UserSessionRestoreDecision.Terminated(
                userSessionId = FAKE_USER_SESSION_ID_2,
                backgroundOnly = true,
                reason = EmbUserSessionTerminationReasonValues.MAX_DURATION_REACHED,
            ),
        )

        val attributes = checkNotNull(getStoredParts().single().getSessionPartSpan()?.attributes)
        assertNull(attributes.findAttributeValue(EmbSessionAttributes.EMB_IN_BACKGROUND_ONLY_SESSION))
    }

    @Test
    fun `session payload that doesn't contain session part span will not be resurrected`() {
        noSessionPartSpanEnvelope.resurrectPayload()
        assertResurrectionFailure()
    }

    @Test
    fun `resurrection failure deletes cache file and logs unrecoverable error`() {
        cacheStorageService.addPayload(
            metadata = sessionMetadata,
            data = deadSessionEnvelope,
        )
        serializer.errorOnNextOperation()
        resurrectInBackground()
        assertResurrectionFailure()
    }

    @Test
    fun `session payload skipped without error when cache returns null stream`() {
        cacheStorageService.addFakePayload(sessionMetadata)
        val service = serviceWithPayloadStream(null)

        service.resurrectOldPayloads(nativeCrashServiceProvider = { nativeCrashService })

        assertEquals(0, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
        assertEquals(1, cacheStorageService.deleteCount.get())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `session payload skipped and tracked and stream closed when gzip header is bad`() {
        cacheStorageService.addFakePayload(sessionMetadata)
        val stream = CloseTrackingInputStream("hi there".toByteArray())
        val service = serviceWithPayloadStream(stream)

        service.resurrectOldPayloads(nativeCrashServiceProvider = { nativeCrashService })

        assertEquals(0, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
        assertEquals(1, cacheStorageService.deleteCount.get())
        val error = errorHandler.sdkErrorMessages.single()
        assertEquals(SdkErrorType.PayloadResurrectionPayloadFail.toString(), error.msg)
        assertTrue(error.throwable is ZipException)
        assertTrue(stream.closed)
    }

    @Test
    fun `session payload skipped without error and stream closed when gzip header is truncated`() {
        cacheStorageService.addFakePayload(sessionMetadata)
        // the gzip magic and compression method, then EOF before the rest of the header
        val stream = CloseTrackingInputStream(byteArrayOf(0x1f, 0x8b.toByte(), 0x08))
        val service = serviceWithPayloadStream(stream)

        service.resurrectOldPayloads(nativeCrashServiceProvider = { nativeCrashService })

        assertEquals(0, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
        assertEquals(1, cacheStorageService.deleteCount.get())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
        assertTrue(stream.closed)
    }

    @Test
    fun `a session payload larger than the maximum file size is not resurrected`() {
        cacheStorageService.addPayload(metadata = sessionMetadata, data = deadSessionEnvelope)
        val service = serviceWithMaxPayloadBytes(cachedSizeOf(sessionMetadata) - 1)
        service.resurrectOldPayloads(nativeCrashServiceProvider = { nativeCrashService })
        assertResurrectionFailure()
    }

    @Test
    fun `a session payload exactly at the maximum file size is resurrected`() {
        cacheStorageService.addPayload(metadata = sessionMetadata, data = deadSessionEnvelope)
        val service = serviceWithMaxPayloadBytes(cachedSizeOf(sessionMetadata))
        service.resurrectOldPayloads(nativeCrashServiceProvider = { nativeCrashService })

        assertEquals(1, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a session payload is resurrected under the production file size limit`() {
        cacheStorageService.addPayload(metadata = sessionMetadata, data = deadSessionEnvelope)
        assertTrue(cachedSizeOf(sessionMetadata) < MAX_CACHED_PAYLOAD_BYTES)
        resurrectInBackground()

        assertEquals(1, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a session payload that decompresses past the cap is deleted and the next payload is resurrected`() {
        cacheStorageService.store(sessionMetadata) { stream ->
            stream.write(ByteArray(MAX_DECOMPRESSED_PAYLOAD_BYTES.toInt()) { ' '.code.toByte() })
            serializer.toJson(deadSessionEnvelope, Envelope.sessionEnvelopeSerializer, stream)
        }
        assertTrue(cachedSizeOf(sessionMetadata) < MAX_CACHED_PAYLOAD_BYTES)
        val nextMetadata = fakeSessionStoredTelemetryMetadata2.copy(complete = false)
        cacheStorageService.addPayload(
            metadata = nextMetadata,
            data = fakeIncompleteSessionEnvelope(userSessionId = "session-b", startMs = nextMetadata.timestamp),
        )

        resurrectInBackground()

        assertEquals(
            listOf(FAKE_USER_SESSION_ID_2 to FAKE_SESSION_PART_ID_2),
            payloadStorageService.storedPayloadMetadata().map { it.userSessionId to it.sessionPartId },
        )
        assertEquals(0, cacheStorageService.storedPayloadCount())
        val error = errorHandler.sdkErrorMessages.single()
        assertEquals(SdkErrorType.PayloadResurrectionPayloadFail.toString(), error.msg)
        assertEquals(OVERSIZED_DECOMPRESSED_PAYLOAD_MSG, error.throwable?.message)
    }

    @Test
    fun `a session payload exactly at the decompressed cap is resurrected`() {
        cacheStorageService.addPayload(metadata = sessionMetadata, data = deadSessionEnvelope)
        val decompressedSize = GZIPInputStream(cacheStorageService.loadPayloadAsStream(sessionMetadata)).use {
            it.readBytes().size.toLong()
        }
        val service =
            serviceWithMaxPayloadBytes(MAX_CACHED_PAYLOAD_BYTES, maxDecompressedPayloadBytes = decompressedSize)
        service.resurrectOldPayloads(nativeCrashServiceProvider = { nativeCrashService })

        assertEquals(1, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a cached crash envelope larger than the maximum file size does not abort resurrection`() {
        val deadSessionCrashData = createNativeCrashData(
            nativeCrashId = "native-crash-1",
            sessionPartId = "no-session-id",
        )
        cacheStorageService.addPayload(
            metadata = fakeCachedCrashEnvelopeMetadata,
            data = fakeEmptyLogEnvelope(),
        )
        nativeCrashService.addNativeCrashData(deadSessionCrashData)

        val service = serviceWithMaxPayloadBytes(cachedSizeOf(fakeCachedCrashEnvelopeMetadata) - 1)
        service.resurrectOldPayloads(nativeCrashServiceProvider = { nativeCrashService })

        assertEquals(0, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
        assertTrue(cachedLogEnvelopeStore.createdEnvelopes.isEmpty())

        assertEquals(1, nativeCrashService.nativeCrashesSent.size)
        assertEquals(deadSessionCrashData, nativeCrashService.nativeCrashesSent.single().first)

        assertEquals(
            listOf(SdkErrorType.PayloadResurrectionPayloadFail.toString()),
            errorHandler.sdkErrorMessages.map { it.msg },
        )
    }

    @Test
    fun `sessionless native crash sent without envelope data when crash envelope stream returns null`() {
        val deadSessionCrashData = createNativeCrashData(
            nativeCrashId = "native-crash-1",
            sessionPartId = "no-session-id",
        )
        cacheStorageService.addPayload(
            metadata = fakeCachedCrashEnvelopeMetadata,
            data = fakeEmptyLogEnvelope(),
        )
        nativeCrashService.addNativeCrashData(deadSessionCrashData)

        val service = serviceWithPayloadStream(null)
        service.resurrectOldPayloads(nativeCrashServiceProvider = { nativeCrashService })

        assertEquals(0, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
        assertTrue(cachedLogEnvelopeStore.createdEnvelopes.isEmpty())

        assertEquals(1, nativeCrashService.nativeCrashesSent.size)
        with(nativeCrashService.nativeCrashesSent.first()) {
            assertEquals(deadSessionCrashData, first)
        }

        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `session payload that contains more than one span will not be resurrected`() {
        multipleSessionPartSpanEnvelope.resurrectPayload()
        assertResurrectionFailure()
    }

    @Test
    fun `multiple native crashes will be resurrected properly with the crash data sent separately`() {
        val deadSessionCrashData = createNativeCrashData(
            nativeCrashId = "native-crash-1",
            sessionPartId = deadSessionEnvelope.getSessionPartId(),
        )
        nativeCrashService.addNativeCrashData(deadSessionCrashData)
        cacheStorageService.addPayload(
            metadata = sessionMetadata,
            data = deadSessionEnvelope,
        )

        val oldResource = fakeEnvelopeResource.copy(appVersion = "1.4", sdkVersion = "6.13", osVersion = "10")
        val oldMetadata = fakeEnvelopeMetadata.copy(userId = "old-user")
        val earlierDeadSession = fakeIncompleteSessionEnvelope(
            userSessionId = "anotherFakeSessionId",
            sessionPartId = "anotherFakeSessionPartId",
            startMs = deadSessionEnvelope.getStartTime() - 100_000L,
            sessionProperties = mapOf("prop" to "earlier"),
            resource = oldResource,
            metadata = oldMetadata,

        )
        val earlierSessionCrashData = createNativeCrashData(
            nativeCrashId = "native-crash-2",
            sessionPartId = earlierDeadSession.getSessionPartId(),
        )
        val earlierDeadSessionMetadata = StoredTelemetryMetadata(
            timestamp = earlierDeadSession.getStartTime(),
            uuid = "fake-uuid",
            processIdentifier = "fakePid",
            envelopeType = SupportedEnvelopeType.Session,
            complete = false,
        )
        nativeCrashService.addNativeCrashData(earlierSessionCrashData)
        cacheStorageService.addPayload(
            metadata = earlierDeadSessionMetadata,
            data = earlierDeadSession,
        )

        resurrectInBackground()

        val sessionEnvelopes = getStoredParts()
        val sessionMetadataList = payloadStorageService.storedPayloadMetadata()
        assertEquals(2, sessionEnvelopes.size)

        with(sessionMetadataList.first()) {
            assertEquals(sessionMetadata.copy(complete = true), this)
        }
        with(sessionEnvelopes.first()) {
            assertEquals(deadSessionEnvelope.getUserSessionId(), getUserSessionId())
            assertEquals(
                "native-crash-1",
                getSessionPartSpan()?.attributes?.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID),
            )
            assertEquals(
                "foreground",
                getSessionPartSpan()?.attributes?.findAttributeValue(EmbSessionAttributes.EMB_STATE),
            )
        }

        with(sessionMetadataList.last()) {
            assertEquals(earlierDeadSessionMetadata.copy(complete = true), this)
        }
        with(sessionEnvelopes.last()) {
            assertEquals(earlierDeadSession.getUserSessionId(), getUserSessionId())
            assertEquals(
                "native-crash-2",
                getSessionPartSpan()?.attributes?.findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID),
            )
            assertEquals(
                "foreground",
                getSessionPartSpan()?.attributes?.findAttributeValue(EmbSessionAttributes.EMB_STATE),
            )
        }

        val createdEnvelopes = cachedLogEnvelopeStore.createdEnvelopes
        assertEquals(2, createdEnvelopes.size)
        with(createdEnvelopes.first()) {
            assertEquals(fakeEnvelopeResource, resource)
            assertEquals(fakeEnvelopeMetadata, metadata)
        }
        with(createdEnvelopes.last()) {
            assertEquals(oldResource, resource)
            assertEquals(oldMetadata, metadata)
        }

        assertEquals(2, nativeCrashService.nativeCrashesSent.size)
        with(nativeCrashService.nativeCrashesSent.first()) {
            assertEquals(deadSessionCrashData, first)
            assertTrue(second.keys.none { it.isEmbraceAttributeName() })
        }
        with(nativeCrashService.nativeCrashesSent.last()) {
            assertEquals(earlierSessionCrashData, first)
            assertEquals(
                "earlier",
                second.findAttributeValue(second.keys.single { it.isEmbraceAttributeName() }),
            )
        }
    }

    @Test
    fun `native crashes without sessions are sent properly`() {
        val deadSessionCrashData = createNativeCrashData(
            nativeCrashId = "native-crash-1",
            sessionPartId = "no-session-id",
        )
        cacheStorageService.addPayload(
            metadata = fakeCachedCrashEnvelopeMetadata,
            data = fakeEmptyLogEnvelope(
                resource = fakeLaterEnvelopeResource,
                metadata = fakeLaterEnvelopeMetadata,
            ),
        )
        nativeCrashService.addNativeCrashData(deadSessionCrashData)
        resurrectInBackground()

        assertEquals(0, payloadStorageService.storedPayloadCount())

        with(cachedLogEnvelopeStore.createdEnvelopes.single()) {
            assertEquals(fakeLaterEnvelopeResource, resource)
            assertEquals(fakeLaterEnvelopeMetadata, metadata)
        }

        assertEquals(1, nativeCrashService.nativeCrashesSent.size)
        with(nativeCrashService.nativeCrashesSent.first()) {
            assertEquals(deadSessionCrashData, first)
            assertTrue(second.keys.none { it.isEmbraceAttributeName() || EmbSessionAttributes.EMB_STATE == it })
        }
    }

    @Test
    fun `a native crash of a session part still on disk is left for the reader, and the rest are sent and deleted`() {
        val pendingCrash = createNativeCrashData(nativeCrashId = "native-crash-1", sessionPartId = "pending-part-id")
        val sessionlessCrash = createNativeCrashData(nativeCrashId = "native-crash-2", sessionPartId = "no-session-id")
        nativeCrashService.addNativeCrashData(pendingCrash)
        nativeCrashService.addNativeCrashData(sessionlessCrash)
        resurrectInBackground(pendingSessionPartIds = setOf("pending-part-id"))

        assertEquals(listOf(sessionlessCrash), nativeCrashService.nativeCrashesSent.map { it.first })
        assertEquals(listOf(pendingCrash), nativeCrashService.getNativeCrashes())
    }

    @Test
    fun `parts and native crashes are kept for the next launch when a crash has sealed the intake`() {
        val crashOfPart = createNativeCrashData(nativeCrashId = "native-crash-1", sessionPartId = FAKE_SESSION_PART_ID)
        val sessionlessCrash = createNativeCrashData(nativeCrashId = "native-crash-2", sessionPartId = "no-session-id")
        nativeCrashService.addNativeCrashData(crashOfPart)
        nativeCrashService.addNativeCrashData(sessionlessCrash)
        cacheStorageService.addPayload(sessionMetadata, deadSessionEnvelope)
        cacheStorageService.addPayload(fakeCachedCrashEnvelopeMetadata, fakeEmptyLogEnvelope())
        var listenerCalled = false
        resurrectionService.addResurrectionCompleteListener { listenerCalled = true }

        // the app crashes during the pass: the crash's log is taken, then the crash teardown shuts the intake down
        intakeService.take(fakeEmptyLogEnvelope(), jvmCrashLogMetadata, null, null).get()
        intakeService.shutdown()
        resurrectInBackground()

        // nothing newer may be delivered before the next launch resurrects what was left
        assertFalse(listenerCalled)
        assertEquals(listOf(jvmCrashLogMetadata), payloadStorageService.storedPayloadMetadata())
        assertEquals(
            setOf(sessionMetadata, fakeCachedCrashEnvelopeMetadata),
            cacheStorageService.storedPayloadMetadata().toSet(),
        )
        assertEquals(listOf(crashOfPart, sessionlessCrash), nativeCrashService.getNativeCrashes())
    }

    @Test
    fun `a part and native crashes are kept when the intake's worker has shut down, as when the SDK shuts down`() {
        val crash = createNativeCrashData(nativeCrashId = "native-crash-1", sessionPartId = "no-session-id")
        nativeCrashService.addNativeCrashData(crash)
        val cancellingIntakeService = object : IntakeService {
            override fun shutdown() {}
            override fun take(
                intake: Envelope<*>,
                metadata: StoredTelemetryMetadata,
                staleEntry: StoredTelemetryMetadata?,
                onStored: (() -> Unit)?,
            ): Future<IntakeResult> = FutureTask { IntakeResult.Stored }.apply { cancel(false) }
        }
        val service = PayloadResurrectionServiceImpl(
            intakeService = cancellingIntakeService,
            payloadStorageService = payloadStorageService,
            cacheStorageService = cacheStorageService,
            cachedLogEnvelopeStore = cachedLogEnvelopeStore,
            errorHandler = errorHandler,
            serializer = serializer,
        )
        cacheStorageService.addPayload(sessionMetadata, deadSessionEnvelope)
        var listenerCalled = false
        service.addResurrectionCompleteListener { listenerCalled = true }

        assertEquals(
            ResurrectionOutcome.Interrupted,
            service.resurrectOldPayloads(nativeCrashServiceProvider = { nativeCrashService }),
        )
        assertFalse(listenerCalled)
        assertEquals(listOf(sessionMetadata), cacheStorageService.storedPayloadMetadata())
        assertEquals(listOf(crash), nativeCrashService.getNativeCrashes())
    }

    @Test
    fun `native crashes without sessions or cached crash envelopes sent`() {
        val deadSessionCrashData = createNativeCrashData(
            nativeCrashId = "native-crash-1",
            sessionPartId = "no-session-id",
        )
        nativeCrashService.addNativeCrashData(deadSessionCrashData)
        resurrectInBackground()

        assertEquals(0, payloadStorageService.storedPayloadCount())

        assertTrue(cachedLogEnvelopeStore.createdEnvelopes.isEmpty())
        assertEquals(1, nativeCrashService.nativeCrashesSent.size)
        with(nativeCrashService.nativeCrashesSent.first()) {
            assertEquals(deadSessionCrashData, first)
            assertTrue(second.keys.none { it.isEmbraceAttributeName() || EmbSessionAttributes.EMB_STATE == it })
        }
    }

    @Test
    fun `dead session is resurrected with no crashId when nativeCrashService is null`() {
        cacheStorageService.addPayload(
            metadata = sessionMetadata,
            data = deadSessionEnvelope,
        )
        resurrectInBackground({ null })

        val storedMetadata = payloadStorageService.storedPayloadMetadata().single()
        assertEquals(fakeCachedSessionStoredTelemetryMetadata.copy(complete = true), storedMetadata)
        assertEquals(0, cacheStorageService.storedPayloadCount())
        val sessionPartSpan = checkNotNull(getStoredParts().single().getSessionPartSpan())
        assertNull(checkNotNull(sessionPartSpan.attributes).findAttributeValue(EmbSessionAttributes.EMB_CRASH_ID))
    }

    @Test
    fun `resurrection completes even if a listener throws`() {
        val latch = CountDownLatch(1)
        cacheStorageService.addPayload(sessionMetadata, deadSessionEnvelope)
        resurrectionService.addResurrectionCompleteListener {
            throw IllegalStateException()
        }
        resurrectionService.addResurrectionCompleteListener {
            latch.countDown()
        }

        resurrectInBackground()
        latch.await(1000, TimeUnit.MILLISECONDS)
        assertEquals(1, payloadStorageService.storedPayloadCount())
    }

    @Test
    fun `resurrection timeout not logged when future throws timeout on get`() {
        val hangingIntakeService = object : IntakeService {
            override fun shutdown() {}
            override fun take(
                intake: Envelope<*>,
                metadata: StoredTelemetryMetadata,
                staleEntry: StoredTelemetryMetadata?,
                onStored: (() -> Unit)?,
            ): Future<IntakeResult> {
                return object : Future<IntakeResult> {
                    override fun cancel(mayInterruptIfRunning: Boolean) = false
                    override fun isCancelled() = false
                    override fun isDone() = false
                    override fun get() = throw TimeoutException("test")
                    override fun get(timeout: Long, unit: TimeUnit) = throw TimeoutException("test")
                }
            }
        }
        val service = PayloadResurrectionServiceImpl(
            intakeService = hangingIntakeService,
            payloadStorageService = payloadStorageService,
            cacheStorageService = cacheStorageService,
            cachedLogEnvelopeStore = cachedLogEnvelopeStore,
            errorHandler = errorHandler,
            serializer = serializer,
        )

        cacheStorageService.addPayload(sessionMetadata, deadSessionEnvelope)

        var listenerCalled = false
        service.addResurrectionCompleteListener { listenerCalled = true }
        val outcome = service.resurrectOldPayloads(nativeCrashServiceProvider = { nativeCrashService })

        // a timed-out intake isn't a refusal: the pass completes
        assertEquals(ResurrectionOutcome.Complete, outcome)
        assertTrue(listenerCalled)
        assertTrue(errorHandler.sdkErrorMessages.none { it.throwable is TimeoutException })
    }

    /**
     * Runs resurrection on a background thread to simulate what happens in production
     */
    private fun resurrectInBackground(
        nativeCrashServiceProvider: () -> NativeCrashService? = { nativeCrashService },
        restoreDecision: UserSessionRestoreDecision? = null,
        pendingSessionPartIds: Set<String> = emptySet(),
    ) {
        val thread = Thread {
            resurrectionService.resurrectOldPayloads(nativeCrashServiceProvider, { restoreDecision }, { pendingSessionPartIds })
        }
        thread.start()
        thread.join(5000)
    }

    private fun Envelope<SessionPartPayload>.resurrectPayload(metadata: StoredTelemetryMetadata = sessionMetadata) {
        cacheStorageService.addPayload(
            metadata = metadata,
            data = this,
        )
        resurrectInBackground()
    }

    private fun getStoredParts(): List<Envelope<SessionPartPayload>> {
        return payloadStorageService.storedPayloads().map { bytes ->
            serializer.fromJson(
                GZIPInputStream(ByteArrayInputStream(bytes)),
                Envelope.sessionEnvelopeSerializer,
            )
        }
    }

    private fun cachedSizeOf(metadata: StoredTelemetryMetadata): Long =
        checkNotNull(cacheStorageService.payloadSizeBytes(metadata))

    private fun serviceWithMaxPayloadBytes(
        maxPayloadBytes: Long,
        maxDecompressedPayloadBytes: Long = MAX_DECOMPRESSED_PAYLOAD_BYTES,
    ): PayloadResurrectionServiceImpl {
        return PayloadResurrectionServiceImpl(
            intakeService = IntakeServiceImpl(
                schedulingService,
                payloadStorageService,
                cacheStorageService,
                errorHandler,
                serializer,
                PriorityWorker(intakeExecutor),
                spanRollup,
            ),
            payloadStorageService = payloadStorageService,
            cacheStorageService = cacheStorageService,
            cachedLogEnvelopeStore = cachedLogEnvelopeStore,
            errorHandler = errorHandler,
            serializer = serializer,
            maxPayloadBytes = maxPayloadBytes,
            maxDecompressedPayloadBytes = maxDecompressedPayloadBytes,
        )
    }

    private fun serviceWithPayloadStream(payloadStream: InputStream?): PayloadResurrectionServiceImpl {
        val nullStreamCacheStorage = object : PayloadStorageService by cacheStorageService {
            override fun loadPayloadAsStream(metadata: StoredTelemetryMetadata): InputStream? = payloadStream
        }
        return PayloadResurrectionServiceImpl(
            intakeService = IntakeServiceImpl(
                schedulingService,
                payloadStorageService,
                nullStreamCacheStorage,
                errorHandler,
                serializer,
                PriorityWorker(intakeExecutor),
                spanRollup,
            ),
            payloadStorageService = payloadStorageService,
            cacheStorageService = nullStreamCacheStorage,
            cachedLogEnvelopeStore = cachedLogEnvelopeStore,
            errorHandler = errorHandler,
            serializer = serializer,
        )
    }

    private fun createNativeCrashData(
        nativeCrashId: String,
        sessionPartId: String,
    ) = NativeCrashData(
        nativeCrashId = nativeCrashId,
        sessionPartId = sessionPartId,
        userSessionId = "fake-user-session-id",
        timestamp = 0L,
        crash = null,
        symbols = null,
    )

    private fun assertResurrectionFailure() {
        assertEquals(0, payloadStorageService.storedPayloadCount())
        assertEquals(0, cacheStorageService.storedPayloadCount())
        assertEquals(1, errorHandler.sdkErrorMessages.size)
        assertEquals(
            SdkErrorType.PayloadResurrectionPayloadFail.toString(),
            errorHandler.sdkErrorMessages.single().msg,
        )
    }

    private companion object {
        private val startedSnapshot = perfSpanSnapshot.toEmbracePayload()
        val sessionMetadata = fakeCachedSessionStoredTelemetryMetadata
        val deadSessionEnvelope = fakeIncompleteSessionEnvelope(
            startMs = sessionMetadata.timestamp,
        )
        val messedUpSessionEnvelope = with(deadSessionEnvelope) {
            copy(
                data = data.copy(
                    spans = listOf(
                        startedSnapshot.copy(endTimeNanos = checkNotNull(startedSnapshot.startTimeNanos) + 10000000L),
                    ),
                    spanSnapshots = data.spanSnapshots?.plus(listOfNotNull(startedSnapshot)),
                ),
            )
        }
        val noSessionPartSpanEnvelope = deadSessionEnvelope.copy(
            data = deadSessionEnvelope.data.copy(
                spanSnapshots = emptyList(),
            ),
        )
        val multipleSessionPartSpanEnvelope = deadSessionEnvelope.copy(
            data = deadSessionEnvelope.data.copy(
                spanSnapshots = deadSessionEnvelope.data.spanSnapshots?.plus(
                    checkNotNull(
                        FakeEmbraceSdkSpan.sessionPartSpan(
                            userSessionId = "fake-session-span-id",
                            startTimeMs = deadSessionEnvelope.getStartTime() + 1001L,
                        ).snapshot(),
                    ),
                ),
            ),
        )
        val fakeCachedCrashEnvelopeMetadata = StoredTelemetryMetadata(
            timestamp = 1000L,
            uuid = "old-session-id",
            processIdentifier = "old-process-id",
            envelopeType = SupportedEnvelopeType.Crash,
            complete = false,
            payloadType = PayloadType.Unknown,
        )
        val jvmCrashLogMetadata = StoredTelemetryMetadata(
            timestamp = 2000L,
            uuid = "jvm-crash-log",
            processIdentifier = "new-process-id",
            envelopeType = SupportedEnvelopeType.Crash,
            complete = true,
            payloadType = PayloadType.JvmCrash,
        )
    }

    private class CloseTrackingInputStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false

        override fun close() {
            closed = true
            super.close()
        }
    }
}
