@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogLimitingService
import io.embrace.android.embracesdk.fakes.FakeMetadataService
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.capture.experiment.ExperimentTrackingServiceImpl
import io.embrace.android.embracesdk.internal.capture.experiment.TrackedData
import io.embrace.android.embracesdk.internal.session.LifeEventType
import io.embrace.android.embracesdk.internal.session.SessionPartToken
import io.embrace.android.embracesdk.internal.session.UserSessionMetadata
import io.embrace.android.embracesdk.semconv.EmbAppAttributes
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EmbUserSessionTerminationReasonValues
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.opentelemetry.kotlin.semconv.UserAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal class SessionPartSpanAttrPopulatorImplTest {

    private val zygote = SessionPartToken(
        sessionPartId = "id",
        userSessionId = "fake-user-session-id",
        startTime = 1,
        processState = ProcessState.Foreground,
        isColdStart = false,
        startType = LifeEventType.State,
        userSessionPartIndex = 5,
        sessionPartNumber = 12,
    )
    private val userSession = testClassifiedUserSession(isBackgroundOnly = false)
    private val backgroundOnlyUserSession = testClassifiedUserSession(isBackgroundOnly = true)
    private lateinit var populator: SessionPartSpanAttrPopulatorImpl
    private lateinit var destination: FakeTelemetryDestination

    @Before
    fun setUp() {
        destination = FakeTelemetryDestination()
        populator = SessionPartSpanAttrPopulatorImpl(
            destination,
            { 0 },
            { 7 },
            FakeLogLimitingService(),
            FakeMetadataService(),
            PROCESS_ID,
            {},
        )
    }

    @Test
    fun `start attributes populated with user session`() {
        populator.populateSessionPartSpanStartAttrs(zygote, userSession)

        val attrs = destination.attributes
        assertEquals("false", attrs[EmbSessionAttributes.EMB_COLD_START])
        assertEquals("5", attrs[EmbSessionAttributes.EMB_USER_SESSION_PART_INDEX])
        assertEquals("12", attrs[EmbSessionAttributes.EMB_SESSION_PART_NUMBER])
        assertEquals("foreground", attrs[EmbSessionAttributes.EMB_STATE])
        assertEquals("false", attrs[EmbSessionAttributes.EMB_CLEAN_EXIT])
        assertEquals("true", attrs[EmbSessionAttributes.EMB_TERMINATED])
        assertEquals("state", attrs[EmbSessionAttributes.EMB_SESSION_START_TYPE])
        assertEquals("1000", attrs[EmbSessionAttributes.EMB_USER_SESSION_START_TS])
        assertEquals("user-session-uuid", attrs[EmbSessionAttributes.EMB_USER_SESSION_ID])
        assertEquals("3", attrs[EmbSessionAttributes.EMB_USER_SESSION_NUMBER])
        assertEquals("43200", attrs[EmbSessionAttributes.EMB_USER_SESSION_MAX_DURATION_SECONDS])
        assertEquals("1800", attrs[EmbSessionAttributes.EMB_USER_SESSION_INACTIVITY_TIMEOUT_SECONDS])
        assertEquals("id", attrs[EmbSessionAttributes.EMB_SESSION_PART_ID])
        assertEquals(PROCESS_ID, attrs[EmbSessionAttributes.EMB_PROCESS_IDENTIFIER])
        assertFalse(attrs.containsKey(EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART))
    }

    @Test
    fun `background-only marker stamped on session part span`() {
        populator.populateSessionPartSpanStartAttrs(zygote, backgroundOnlyUserSession)

        val attrs = destination.attributes
        assertEquals("1", attrs[EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART])
        assertEquals("user-session-uuid", attrs[EmbSessionAttributes.EMB_USER_SESSION_ID])
    }

    @Test
    fun `start attributes populated without user session`() {
        populator.populateSessionPartSpanStartAttrs(zygote, userSession = null)

        val attrs = destination.attributes
        assertEquals("false", attrs[EmbSessionAttributes.EMB_COLD_START])
        assertEquals("12", attrs[EmbSessionAttributes.EMB_SESSION_PART_NUMBER])
        assertEquals("foreground", attrs[EmbSessionAttributes.EMB_STATE])
        assertEquals("false", attrs[EmbSessionAttributes.EMB_CLEAN_EXIT])
        assertEquals("true", attrs[EmbSessionAttributes.EMB_TERMINATED])
        assertEquals("state", attrs[EmbSessionAttributes.EMB_SESSION_START_TYPE])
        assertEquals("", attrs[EmbSessionAttributes.EMB_SESSION_PART_ID])
        assertEquals("", attrs[EmbSessionAttributes.EMB_USER_SESSION_ID])

        assertFalse(attrs.containsKey(EmbSessionAttributes.EMB_USER_SESSION_PART_INDEX))
        assertFalse(attrs.containsKey(EmbSessionAttributes.EMB_USER_SESSION_NUMBER))
        assertFalse(attrs.containsKey(EmbSessionAttributes.EMB_USER_SESSION_START_TS))
        assertFalse(attrs.containsKey(EmbSessionAttributes.EMB_USER_SESSION_MAX_DURATION_SECONDS))
        assertFalse(attrs.containsKey(EmbSessionAttributes.EMB_USER_SESSION_INACTIVITY_TIMEOUT_SECONDS))
        assertFalse(attrs.containsKey(EmbCommonAttributes.EMB_EXPERIMENTS))
    }

    @Test
    fun `end attributes populated for non-cold start`() {
        populator.populateSessionPartSpanEndAttrs(LifeEventType.State, "crashId", false, emptyMap())

        val attrs = destination.attributes
        val expected = mapOf(
            EmbSessionAttributes.EMB_CLEAN_EXIT to "true",
            EmbSessionAttributes.EMB_TERMINATED to "false",
            EmbSessionAttributes.EMB_CRASH_ID to "crashId",
            EmbSessionAttributes.EMB_SESSION_END_TYPE to "state",
            EmbSessionAttributes.EMB_ERROR_LOG_COUNT to "0",
            EmbSessionAttributes.EMB_DISK_FREE_BYTES to "500000000",
        )
        assertEquals(expected, attrs)
    }

    @Test
    fun `end attributes populated for cold start`() {
        populator.populateSessionPartSpanEndAttrs(LifeEventType.State, null, true, emptyMap())

        val attrs = destination.attributes
        val expected = mapOf(
            EmbSessionAttributes.EMB_CLEAN_EXIT to "true",
            EmbSessionAttributes.EMB_TERMINATED to "false",
            EmbSessionAttributes.EMB_SESSION_END_TYPE to "state",
            EmbSessionAttributes.EMB_STARTUP_DURATION to "0",
            EmbAppAttributes.EMB_APP_VERSION_STARTUP_COUNTER to "7",
            EmbSessionAttributes.EMB_ERROR_LOG_COUNT to "0",
            EmbSessionAttributes.EMB_DISK_FREE_BYTES to "500000000",
        )
        assertEquals(expected, attrs)
    }

    @Test
    fun `end attributes - final session part`() {
        populator.populateSessionPartSpanEndAttrs(
            LifeEventType.State,
            null,
            false,
            mapOf(
                EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART to "1",
                EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON to EmbUserSessionTerminationReasonValues.MANUAL,
            ),
        )

        val attrs = destination.attributes
        val expected = mapOf(
            EmbSessionAttributes.EMB_CLEAN_EXIT to "true",
            EmbSessionAttributes.EMB_TERMINATED to "false",
            EmbSessionAttributes.EMB_SESSION_END_TYPE to "state",
            EmbSessionAttributes.EMB_ERROR_LOG_COUNT to "0",
            EmbSessionAttributes.EMB_DISK_FREE_BYTES to "500000000",
            EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART to "1",
            EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON to "manual",
        )
        assertEquals(expected, attrs)
    }

    @Test
    fun `starting a part publishes the experiment records`() {
        var publishCount = 0
        populator = SessionPartSpanAttrPopulatorImpl(
            destination = destination,
            startupDurationProvider = { 0 },
            appVersionStartupCounterProvider = { 7 },
            logLimitingService = FakeLogLimitingService(),
            metadataService = FakeMetadataService(),
            processIdentifier = PROCESS_ID,
            publishExperimentRecords = { publishCount++ },
        )

        populator.populateSessionPartSpanStartAttrs(sessionPart = zygote, userSession = null)
        assertEquals(1, publishCount)

        populator.populateSessionPartSpanEndAttrs(LifeEventType.State, null, false, emptyMap())
        assertEquals(1, publishCount)
    }

    @Test
    fun `an experiment tracked while a new part writes its records stays on the part`() {
        val sink = FakeTelemetryDestination()
        val pauseNextRecordsWrite = AtomicBoolean(false)
        val partWriteEntered = CountDownLatch(1)
        val releasePartWrite = CountDownLatch(1)
        val trackerWrote = CountDownLatch(1)
        // pauses the part's write of the records until the track below has written them or is waiting on it
        val pausingDestination = object : TelemetryDestination by sink {
            override fun addSessionPartAttribute(key: String, value: Any) {
                if (key == EmbCommonAttributes.EMB_EXPERIMENTS) {
                    if (pauseNextRecordsWrite.compareAndSet(true, false)) {
                        partWriteEntered.countDown()
                        releasePartWrite.await(30, TimeUnit.SECONDS)
                    } else if (partWriteEntered.count == 0L) {
                        trackerWrote.countDown()
                    }
                }
                sink.addSessionPartAttribute(key, value)
            }
        }
        val experimentService = ExperimentTrackingServiceImpl(
            configService = FakeConfigService(),
            telemetryService = FakeInternalTelemetryService(),
            telemetryDestination = pausingDestination,
        )
        experimentService.track(listOf(TrackedData.experiment(id = "exp1", variant = "a", startTimeMs = 100L)))
        pauseNextRecordsWrite.set(true)
        populator = SessionPartSpanAttrPopulatorImpl(
            destination = pausingDestination,
            startupDurationProvider = { 0 },
            appVersionStartupCounterProvider = { 7 },
            logLimitingService = FakeLogLimitingService(),
            metadataService = FakeMetadataService(),
            processIdentifier = PROCESS_ID,
            publishExperimentRecords = { experimentService.publishRecords() },
        )

        val partStart = thread { populator.populateSessionPartSpanStartAttrs(sessionPart = zygote, userSession = null) }
        var tracker: Thread? = null
        try {
            assertTrue(partWriteEntered.await(5, TimeUnit.SECONDS))
            val started = thread {
                experimentService.track(listOf(TrackedData.experiment(id = "exp2", variant = "b", startTimeMs = 200L)))
            }
            tracker = started
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (trackerWrote.count > 0 && started.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.sleep(1)
            }
            assertTrue(trackerWrote.count == 0L || started.state == Thread.State.BLOCKED)
        } finally {
            releasePartWrite.countDown()
            partStart.join(5_000L)
            tracker?.join(5_000L)
        }
        assertFalse(partStart.isAlive)
        assertFalse(checkNotNull(tracker).isAlive)

        assertEquals("e:exp1:a:100;e:exp2:b:200", sink.attributes[EmbCommonAttributes.EMB_EXPERIMENTS])
    }

    @Test
    fun `user id is added to start attributes when set`() {
        populator = SessionPartSpanAttrPopulatorImpl(
            destination = destination,
            startupDurationProvider = { 0 },
            appVersionStartupCounterProvider = { 7 },
            logLimitingService = FakeLogLimitingService(),
            metadataService = FakeMetadataService(),
            processIdentifier = PROCESS_ID,
            publishExperimentRecords = {},
            userIdProvider = { "user-123" },
        )

        populator.populateSessionPartSpanStartAttrs(sessionPart = zygote, userSession = userSession)

        assertEquals("user-123", destination.attributes[UserAttributes.USER_ID])
    }

    @Test
    fun `clock drift attributes populated when aux clocks available`() {
        val metadataService = FakeMetadataService(
            wallClock = FakeClock(1000L),
            networkClock = FakeClock(950L),
            gnssClock = FakeClock(990L),
        ).apply { precomputeValues() }

        populator = SessionPartSpanAttrPopulatorImpl(
            destination = destination,
            startupDurationProvider = { 0 },
            appVersionStartupCounterProvider = { 7 },
            logLimitingService = FakeLogLimitingService(),
            metadataService = metadataService,
            processIdentifier = PROCESS_ID,
            publishExperimentRecords = {},
        )

        populator.populateSessionPartSpanEndAttrs(LifeEventType.State, "crashId", false, emptyMap())

        val attrs = destination.attributes
        val expected = mapOf(
            EmbSessionAttributes.EMB_CLEAN_EXIT to "true",
            EmbSessionAttributes.EMB_TERMINATED to "false",
            EmbSessionAttributes.EMB_CRASH_ID to "crashId",
            EmbSessionAttributes.EMB_SESSION_END_TYPE to "state",
            EmbSessionAttributes.EMB_ERROR_LOG_COUNT to "0",
            EmbSessionAttributes.EMB_DISK_FREE_BYTES to "500000000",
            EmbSessionAttributes.EMB_CLOCK_NETWORK_DRIFT to "50",
            EmbSessionAttributes.EMB_CLOCK_GNSS_DRIFT to "10",
        )
        assertEquals(expected, attrs)
    }

    private companion object {
        const val PROCESS_ID = "process-id"
    }

    private fun testClassifiedUserSession(isBackgroundOnly: Boolean) = UserSessionMetadata.Classified(
        startTimeMs = 1000L,
        userSessionId = "user-session-uuid",
        userSessionNumber = 3L,
        maxDurationSecs = 43200L,
        inactivityTimeoutSecs = 1800L,
        partIndex = 2,
        lastActivityMs = 1000L,
        isBackgroundOnly = isBackgroundOnly,
    )
}
