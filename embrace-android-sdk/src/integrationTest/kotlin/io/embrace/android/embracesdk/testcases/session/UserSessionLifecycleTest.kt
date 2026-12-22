package io.embrace.android.embracesdk.testcases.session

import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.assertions.getUserSessionTerminationReason
import io.embrace.android.embracesdk.assertions.isBackgroundOnlyPart
import io.embrace.android.embracesdk.assertions.isFinalSessionPart
import io.embrace.android.embracesdk.fakes.FakeOrdinalStore
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.SessionRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.UserSessionRemoteConfig
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.getSessionProperty
import io.embrace.android.embracesdk.internal.store.Ordinal
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EMB_SESSION_PART_ID
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EMB_STATE
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EMB_USER_SESSION_ID
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EMB_USER_SESSION_NUMBER
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EMB_USER_SESSION_PART_INDEX
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EMB_USER_SESSION_START_TS
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EmbUserSessionTerminationReasonValues.BACKGROUND_ONLY_USER_SESSION_FOREGROUNDED
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EmbUserSessionTerminationReasonValues.INACTIVITY
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EmbUserSessionTerminationReasonValues.MANUAL
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EmbUserSessionTerminationReasonValues.MAX_DURATION_REACHED
import io.embrace.android.embracesdk.session.UserSessionEvent
import io.embrace.android.embracesdk.testframework.InMemorySharedPreferences
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule.Companion.DEFAULT_SDK_START_TIME_MS
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.assertions.assertDistinctUserSessions
import io.embrace.android.embracesdk.testframework.assertions.assertFinalPart
import io.embrace.android.embracesdk.testframework.assertions.assertNotFinalPart
import io.embrace.android.embracesdk.testframework.assertions.assertSameUserSession
import io.embrace.android.embracesdk.testframework.assertions.assertSessionOrdinals
import io.embrace.android.embracesdk.testframework.assertions.assertUserSessionNumbers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * Asserts that the user session obeys rules about its lifecycle
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class UserSessionLifecycleTest(
    private val otelSdkMode: OtelSdkMode,
) {

    private val backgroundActivityEnabledConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(100f))
    private val backgroundActivityDisabledConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(0f))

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
    fun `user session created at process start resolves to the foreground session`() {
        testRule.runTest(
            persistedRemoteConfig = backgroundActivityEnabledConfig,
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                val bgSession = getSingleSessionEnvelope(ProcessState.Background)
                val fgSession = getSingleSessionEnvelope(ProcessState.Foreground)

                // the pre-foreground part belongs to the user session created eagerly at process start and classified as regular
                // when the app entered the foreground
                val bgSessionPartSpan = bgSession.findSessionPartSpan()
                val bgAttrs = bgSessionPartSpan.attributes
                assertEquals(fgSession.getUserSessionId(), bgAttrs?.findAttributeValue(EMB_USER_SESSION_ID))
                assertFalse(bgAttrs?.findAttributeValue(EMB_SESSION_PART_ID).isNullOrBlank())
                assertEquals("1", bgAttrs?.findAttributeValue(EMB_USER_SESSION_NUMBER))
                assertEquals("1", bgAttrs?.findAttributeValue(EMB_USER_SESSION_PART_INDEX))
                assertNotNull(bgAttrs?.findAttributeValue(EMB_USER_SESSION_START_TS))
                assertFalse(bgSession.isBackgroundOnlyPart())

                val fgSessionPartSpan = fgSession.findSessionPartSpan()
                assertNotNull(fgSession.getUserSessionId())
                assertEquals("1", fgSessionPartSpan.attributes?.findAttributeValue(EMB_USER_SESSION_NUMBER))
                fgSession.assertNotFinalPart()

                val perfSpanNames = fgSession.findSpansOfType(EmbType.Performance.Default).map { it.name }
                assertFalse(perfSpanNames.contains("emb-app-startup-warm"))
                assertTrue(perfSpanNames.contains("emb-app-startup-cold"))
            }
        )
    }

    @Test
    fun `process foregrounding after the background-startup window splits into background-only then regular session`() {

        testRule.runTest(
            persistedRemoteConfig = backgroundActivityEnabledConfig,
            testCaseAction = {
                clock.tick(6_000L)
                unblockTimerThread()
                recordSession()
            },
            assertAction = {
                val bgSession = getSingleSessionEnvelope(ProcessState.Background)
                val fgSession = getSingleSessionEnvelope(ProcessState.Foreground)

                // The pre-foreground part is the background-only session (number 1): it carries the
                // marker and ends with the background-only termination reason when the app foregrounds.
                val bgAttrs = bgSession.findSessionPartSpan().attributes
                assertTrue(bgSession.isBackgroundOnlyPart())
                assertEquals("1", bgAttrs?.findAttributeValue(EMB_USER_SESSION_NUMBER))
                bgSession.assertFinalPart(BACKGROUND_ONLY_USER_SESSION_FOREGROUNDED)

                // The foreground part is a distinct, regular user session (number 2) - no marker.
                val fgAttrs = fgSession.findSessionPartSpan().attributes
                assertDistinctUserSessions(bgSession, fgSession)
                assertFalse(fgSession.isBackgroundOnlyPart())
                assertEquals("2", fgAttrs?.findAttributeValue(EMB_USER_SESSION_NUMBER))

                // The late foreground is recorded as a warm startup, not cold, and lands in the
                // regular foreground session - the accepted consequence of the fixed window.
                val perfSpanNames = fgSession.findSpansOfType(EmbType.Performance.Default).map { it.name }
                assertTrue(perfSpanNames.contains("emb-app-startup-warm"))
                assertFalse(perfSpanNames.contains("emb-app-startup-cold"))
            }
        )
    }

    @Test
    fun `foregrounding after the background-startup window with background activity disabled starts a regular part`() {
        var launchTimeMs = 0L
        var foregroundTimeMs = 0L

        testRule.runTest(
            persistedRemoteConfig = backgroundActivityDisabledConfig,
            testCaseAction = {
                embrace.addUserSessionProperty("pending-key", "value", PropertyScope.UserSession)
                clock.tick(6_000L)
                unblockTimerThread()
                launchTimeMs = clock.now()
                foregroundTimeMs = recordSession().foregroundTimeMs
            },
            assertAction = {
                val fgSession = getSingleSessionEnvelope()
                val fgSessionPartSpan = fgSession.findSessionPartSpan()
                assertEquals("foreground", fgSessionPartSpan.attributes?.findAttributeValue(EMB_STATE))
                assertFalse(fgSession.isBackgroundOnlyPart())
                assertFalse(fgSession.isFinalSessionPart())
                // the part starts when the launch's first activity is created, just before the foreground
                assertEquals(launchTimeMs, fgSessionPartSpan.startTimeNanos?.nanosToMillis())
                assertTrue(fgSession.findSpansOfType(EmbType.Performance.Default).any { it.name == "emb-app-startup-warm" })
                assertTrue(checkNotNull(fgSession.data.spans).any { it.name == "emb-sdk-init" })
                // the user session created at SDK start ends at the foreground, taking its number and its properties with it
                fgSession.assertSessionOrdinals(userSessionNumber = 2, sessionPartNumber = 2, partIndex = 1)
                assertEquals(foregroundTimeMs.toString(), fgSessionPartSpan.attributes?.findAttributeValue(EMB_USER_SESSION_START_TS))
                assertNull(fgSessionPartSpan.getSessionProperty("pending-key"))
            }
        )
    }

    @Test
    fun `with background activity disabled the user session created at SDK start is announced and current before the first part`() {
        val events = CopyOnWriteArrayList<UserSessionEvent>()
        var idBeforePart: String? = null

        testRule.runTest(
            persistedRemoteConfig = backgroundActivityDisabledConfig,
            sdkConfig = { userSession { addListener { events.add(it) } } },
            testCaseAction = {
                awaitUserSessionEvents()
                idBeforePart = embrace.currentUserSessionId
                assertEquals(1, events.size)
                recordSession()
            },
            assertAction = {
                val userSessionId = getSingleSessionEnvelope().getUserSessionId()
                assertEquals(userSessionId, idBeforePart)
                assertTrue(events.single() is UserSessionEvent.UserSessionActive)
                assertEquals(userSessionId, events.single().userSessionId)
            }
        )
    }

    @Test
    fun `with background activity disabled a foreground after the window ends the user session created at SDK start`() {
        val events = CopyOnWriteArrayList<UserSessionEvent>()
        var idBeforePart: String? = null

        testRule.runTest(
            persistedRemoteConfig = backgroundActivityDisabledConfig,
            sdkConfig = { userSession { addListener { events.add(it) } } },
            testCaseAction = {
                clock.tick(6_000L)
                unblockTimerThread()
                awaitUserSessionEvents()
                idBeforePart = embrace.currentUserSessionId
                recordSession()
                awaitUserSessionEvents()
            },
            assertAction = {
                val userSessionId = getSingleSessionEnvelope().getUserSessionId()
                val pendingId = checkNotNull(idBeforePart)
                assertNotEquals(pendingId, userSessionId)
                assertEquals(
                    listOf("active" to pendingId, "ended" to pendingId, "active" to userSessionId),
                    events.map { (if (it is UserSessionEvent.UserSessionActive) "active" else "ended") to it.userSessionId },
                )
            }
        )
    }

    @Test
    fun `foregrounding after the background-startup window with a restored user session and capture off starts a regular part`() {
        var launchTimeMs = 0L

        testRule.runTest(
            persistedRemoteConfig = backgroundActivityDisabledConfig,
            setupAction = {
                persistUserSession(
                    userSessionId = "aabbccdd11223344aabbccdd11223344",
                    startMs = DEFAULT_SDK_START_TIME_MS - 1_000L,
                    lastActivityMs = DEFAULT_SDK_START_TIME_MS - 100L,
                )
            },
            testCaseAction = {
                clock.tick(6_000L)
                unblockTimerThread()
                embrace.recordSpan("after-window-span") {
                    clock.tick(100)
                }
                launchTimeMs = clock.now()
                recordSession()
            },
            assertAction = {
                val fgSession = getSingleSessionEnvelope()
                val fgSessionPartSpan = fgSession.findSessionPartSpan()
                // the part starts when the launch's first activity is created, just before the foreground
                assertEquals(launchTimeMs, fgSessionPartSpan.startTimeNanos?.nanosToMillis())
                assertFalse(checkNotNull(fgSession.data.spans).any { it.name == "after-window-span" })
            }
        )
    }

    @Test
    fun `persisted background-only user session is not reused by a foreground cold start`() {
        val persistedId = "aabbccdd11223344aabbccdd11223344"
        val startMs = DEFAULT_SDK_START_TIME_MS - 1_000L
        val lastActivityMs = DEFAULT_SDK_START_TIME_MS - 100L
        testRule.runTest(
            persistedRemoteConfig = backgroundActivityEnabledConfig,
            setupAction = {
                persistUserSession(
                    userSessionId = persistedId,
                    startMs = startMs,
                    lastActivityMs = lastActivityMs,
                    isBackgroundOnly = true,
                )
            },
            testCaseAction = { recordSession() },
            assertAction = {
                val bgSession = getSingleSessionEnvelope(ProcessState.Background)
                val fgSession = getSingleSessionEnvelope(ProcessState.Foreground)

                assertEquals(persistedId, bgSession.getUserSessionId())
                assertTrue(bgSession.isBackgroundOnlyPart())
                bgSession.assertFinalPart(BACKGROUND_ONLY_USER_SESSION_FOREGROUNDED)

                assertNotEquals(persistedId, fgSession.getUserSessionId())
                assertFalse(fgSession.isBackgroundOnlyPart())
            }
        )
    }

    @Test
    fun `user session numbers increment and stay out of prefs`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                userSession = UserSessionRemoteConfig(inactivityTimeoutSeconds = 30)
            ),
            testCaseAction = {
                recordSession()
                clock.tick(31_000L)
                recordSession()
            },
            assertAction = {
                assertUserSessionNumbers(
                    envelopes = getSessionEnvelopes(2),
                    userSessionNumbers = listOf(1, 2),
                    sessionPartNumbers = listOf(1, 2)
                )
                assertFalse(testRule.setup.defaultPrefs().contains(Ordinal.Session.key))
            }
        )
    }

    @Test
    fun `user session numbers come from the overridden ordinal store`() {
        testRule.runTest(
            setupAction = {
                ordinalStore = FakeOrdinalStore()
            },
            persistedRemoteConfig = RemoteConfig(
                userSession = UserSessionRemoteConfig(inactivityTimeoutSeconds = 30)
            ),
            testCaseAction = {
                recordSession()
                clock.tick(31_000L)
                recordSession()
            },
            assertAction = {
                assertUserSessionNumbers(
                    envelopes = getSessionEnvelopes(2),
                    userSessionNumbers = listOf(1, 2),
                    sessionPartNumbers = listOf(1, 2)
                )
                assertFalse(testRule.setup.defaultPrefs().contains(Ordinal.UserSession.key))
            }
        )
    }

    @Test
    fun `a full SDK start opens no prefs`() {
        testRule.runTest(
            testCaseAction = {
                recordSession()
                recordSession()
            },
            assertAction = {
                getSessionEnvelopes(2)
                assertEquals(emptySet<String>(), InMemorySharedPreferences.requestedNames(testRule.setup.services.appContext))
            }
        )
    }

    /**
     * NOTE: timer thread is not unblocked so the timer never fires
     */
    @Test
    fun `inactivity timeout detected at foreground with background activity disabled creates a new user session`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                userSession = UserSessionRemoteConfig(inactivityTimeoutSeconds = 30)
            ),
            testCaseAction = {
                val inactivityMs = 30L * 1_000L
                recordSession()
                clock.tick(inactivityMs + 1_000L)
                recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)

                assertDistinctUserSessions(sessions[0], sessions[1])
                assertUserSessionNumbers(
                    envelopes = sessions,
                    userSessionNumbers = listOf(1, 2),
                    sessionPartNumbers = listOf(1, 2)
                )

                // session orchestrator cannot be sure of final session reason, so does not set it
                sessions[0].assertNotFinalPart()
                sessions[1].assertNotFinalPart()
            }
        )
    }

    /**
     * NOTE: this does NOT fire the inactivity timer (no unblockTimerThread). The timeout is detected lazily on the next
     * foreground (TransitionType.InactivityForeground). The timer-driven path is covered separately by
     * `inactivity timer firing in background with capture enabled advances user session number by one each time`.
     */
    @Test
    fun `inactivity timeout detected at foreground with background activity enabled creates a new user session`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                backgroundActivityConfig = BackgroundActivityRemoteConfig(100f),
                userSession = UserSessionRemoteConfig(inactivityTimeoutSeconds = 30),
            ),
            testCaseAction = {
                val inactivityMs = 30L * 1_000L
                recordSession()
                clock.tick(inactivityMs + 1_000L)
                recordSession()
            },
            assertAction = {
                val fgSessions = getSessionEnvelopes(2, ProcessState.Foreground)
                val bgSessions = getSessionEnvelopes(2, ProcessState.Background)

                assertDistinctUserSessions(fgSessions[0], fgSessions[1])
                bgSessions[1].assertFinalPart(INACTIVITY)
                bgSessions[0].assertNotFinalPart()
                fgSessions[0].assertNotFinalPart()
                fgSessions[1].assertNotFinalPart()
            }
        )
    }

    @Test
    fun `inactivity timer firing in background with capture disabled doesn't create a new user session`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                userSession = UserSessionRemoteConfig(inactivityTimeoutSeconds = 30)
            ),
            testCaseAction = {
                recordSession()
                clock.tick(30L * 1_000L + 1_000L)
                unblockTimerThread()
                recordSession()
            },
            assertAction = {
                val sessionParts = getSessionEnvelopes(2)
                assertDistinctUserSessions(sessionParts[0], sessionParts[1])
                assertUserSessionNumbers(
                    envelopes = sessionParts,
                    userSessionNumbers = listOf(1, 2),
                    sessionPartNumbers = listOf(1, 2)
                )
            }
        )
    }

    @Test
    fun `max duration detected at foreground with background activity disabled advances user session number by one`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                userSession = UserSessionRemoteConfig(maxDurationSeconds = 3600)
            ),
            testCaseAction = {
                recordSession()
                clock.tick(3600 * 1_000L + 1_000L + 1)
                recordSession()
            },
            assertAction = {
                val sessionParts = getSessionEnvelopes(2)
                assertDistinctUserSessions(sessionParts[0], sessionParts[1])
                assertUserSessionNumbers(
                    envelopes = sessionParts,
                    userSessionNumbers = listOf(1, 2),
                    sessionPartNumbers = listOf(1, 2)
                )
            }
        )
    }

    @Test
    fun `inactivity timer firing in background with capture enabled advances user session number by one each time`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                backgroundActivityConfig = BackgroundActivityRemoteConfig(100f),
                userSession = UserSessionRemoteConfig(inactivityTimeoutSeconds = 30),
            ),
            testCaseAction = {
                recordSession()
                clock.tick(30L * 1_000L + 1_000L)
                unblockTimerThread()
                clock.tick(10_000L)
                recordSession()
            },
            assertAction = {
                val fgSessions = getSessionEnvelopes(2, ProcessState.Foreground)
                val bgSessionPart = getSessionEnvelopes(expectedSize = 3, state = ProcessState.Background).last()
                assertDistinctUserSessions(fgSessions[0], bgSessionPart)
                assertDistinctUserSessions(bgSessionPart, fgSessions[1])
                assertDistinctUserSessions(fgSessions[0], fgSessions[1])

                fgSessions[0].assertSessionOrdinals(userSessionNumber = 1)
                bgSessionPart.assertSessionOrdinals(userSessionNumber = 2)
                fgSessions[1].assertSessionOrdinals(userSessionNumber = 3)
            }
        )
    }

    @Test
    fun `user session recovers from inactivity timeout with background activity disabled`() =
        runRecoversWithinInactivityTest(backgroundActivityEnabled = false)

    @Test
    fun `user session recovers from inactivity timeout with background activity enabled`() =
        runRecoversWithinInactivityTest(backgroundActivityEnabled = true)

    /**
     * Foregrounding just before the inactivity timeout continues the same user session, whether or not background
     * activity is enabled. Filtering to FOREGROUND envelopes makes the assertion identical across both configs.
     */
    private fun runRecoversWithinInactivityTest(backgroundActivityEnabled: Boolean) {
        val inactivityTimeoutSeconds = 30
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                backgroundActivityConfig = if (backgroundActivityEnabled) {
                    BackgroundActivityRemoteConfig(100f)
                } else {
                    null
                },
                userSession = UserSessionRemoteConfig(inactivityTimeoutSeconds = inactivityTimeoutSeconds),
            ),
            testCaseAction = {
                recordSession()
                clock.tick(inactivityTimeoutSeconds * 1_000L - 1_000L)
                recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2, ProcessState.Foreground)

                assertSameUserSession(sessions[0], sessions[1])
                assertUserSessionNumbers(
                    envelopes = sessions,
                    userSessionNumbers = listOf(1, 1)
                )
                sessions[0].assertNotFinalPart()
                sessions[1].assertNotFinalPart()
            }
        )
    }

    @Test
    fun `load persisted user session in foreground state`() {
        val persistedId = "aabbccdd11223344aabbccdd11223344"
        val startMs = DEFAULT_SDK_START_TIME_MS - 1_000L
        val lastActivityMs = DEFAULT_SDK_START_TIME_MS - 100L
        testRule.runTest(
            setupAction = {
                persistUserSession(userSessionId = persistedId, startMs = startMs, lastActivityMs = lastActivityMs)
            },
            testCaseAction = { recordSession() },
            assertAction = {
                val session = getSingleSessionEnvelope()
                assertEquals(persistedId, session.getUserSessionId())
                session.assertNotFinalPart()
            }
        )
    }

    @Test
    fun `load persisted user session in inactivity timeout state`() {
        val persistedId = "aabbccdd11223344aabbccdd11223344"
        val startMs = DEFAULT_SDK_START_TIME_MS - 3_000_000L
        // lastActivityMs more than inactivity timeout before clock.now(), so the session is inactive
        val defaultInactivityMs = 1800L * 1_000L
        val lastActivityMs = DEFAULT_SDK_START_TIME_MS - defaultInactivityMs - 1L
        testRule.runTest(
            setupAction = {
                persistUserSession(userSessionId = persistedId, startMs = startMs, lastActivityMs = lastActivityMs)
            },
            testCaseAction = { recordSession() },
            assertAction = {
                val session = getSingleSessionEnvelope()
                assertNotEquals(persistedId, session.getUserSessionId())
                session.assertNotFinalPart()
            }
        )
    }

    @Test
    fun `load persisted user session that exceeds max duration`() {
        val persistedId = "aabbccdd11223344aabbccdd11223344"
        // startMs more than max duration before clock.now(), so the session exceeds max duration
        val defaultMaxDurationMs = 43200L * 1_000L
        val startMs = DEFAULT_SDK_START_TIME_MS - defaultMaxDurationMs - 1L
        // lastActivityMs is recent so inactivity check does not fire first
        val lastActivityMs = DEFAULT_SDK_START_TIME_MS - 1_000L
        testRule.runTest(
            setupAction = {
                persistUserSession(userSessionId = persistedId, startMs = startMs, lastActivityMs = lastActivityMs)
            },
            testCaseAction = { recordSession() },
            assertAction = {
                val session = getSingleSessionEnvelope()
                assertNotEquals(persistedId, session.getUserSessionId())
                session.assertNotFinalPart()
            }
        )
    }

    /**
     * NOTE: the timer does not fire because the thread it runs on has not been unblocked
     */
    @Test
    fun `max duration exceeded while backgrounded creates a new user session on the next foreground`() {
        val cfg = UserSessionRemoteConfig(
            maxDurationSeconds = 3600,
            inactivityTimeoutSeconds = 3600,
        )
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                backgroundActivityConfig = BackgroundActivityRemoteConfig(threshold = 100.0f),
                userSession = cfg
            ),
            testCaseAction = {
                recordSession()
                val seconds = checkNotNull(cfg.maxDurationSeconds) * 5
                clock.tick(seconds * 1000L)
                recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                val bgActivities = getSessionEnvelopes(2, state = ProcessState.Background)
                val firstBg = bgActivities[0].findSessionPartSpan()
                val secondBg = bgActivities[1].findSessionPartSpan()
                val firstSession = sessions[0].findSessionPartSpan()
                val secondSession = sessions[1].findSessionPartSpan()

                assertDistinctUserSessions(sessions[0], sessions[1])
                // the cold-start background part belongs to the first user session, created
                // eagerly at process start and resolved to regular at the first foreground
                assertEquals("1", firstBg.attributes?.findAttributeValue(EMB_USER_SESSION_NUMBER))
                assertEquals("1", firstSession.attributes?.findAttributeValue(EMB_USER_SESSION_NUMBER))
                assertEquals("1", secondBg.attributes?.findAttributeValue(EMB_USER_SESSION_NUMBER))
                assertEquals("2", secondSession.attributes?.findAttributeValue(EMB_USER_SESSION_NUMBER))
            }
        )
    }

    @Test
    fun `background-only user session may exceed max duration without being capped`() {
        val maxDurationSeconds = 3600
        val inactivityTimeoutSeconds = 60
        val maxDurationMs = maxDurationSeconds * 1_000L
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                backgroundActivityConfig = BackgroundActivityRemoteConfig(100f),
                userSession = UserSessionRemoteConfig(
                    maxDurationSeconds = maxDurationSeconds,
                    inactivityTimeoutSeconds = inactivityTimeoutSeconds,
                ),
            ),
            testCaseAction = {
                recordSession()
                clock.tick(inactivityTimeoutSeconds * 1_000L + 1_000L)
                unblockTimerThread()
                clock.tick(maxDurationMs + 60_000L)
                recordSession()
            },
            assertAction = {
                val fgSessions = getSessionEnvelopes(2, ProcessState.Foreground)
                val bgSessions = getSessionEnvelopes(3, ProcessState.Background)

                // exactly one part is background-only: the long-lived middle session S2
                val backgroundOnlyParts = bgSessions.filter {
                    it.isBackgroundOnlyPart()
                }
                assertEquals(1, backgroundOnlyParts.size)
                val longBackgroundPart = backgroundOnlyParts.single()

                val userSessionIds = (fgSessions + bgSessions).map { it.getUserSessionId() }.toSet()
                assertEquals(3, userSessionIds.size)

                val span = longBackgroundPart.findSessionPartSpan()
                val partDurationMs = checkNotNull(span.endTimeNanos).nanosToMillis() - checkNotNull(span.startTimeNanos).nanosToMillis()
                assertTrue(partDurationMs > maxDurationMs)
                assertTrue(longBackgroundPart.isFinalSessionPart())
            }
        )
    }

    @Test
    fun `manual session end kill switch does not suppress timer-driven inactivity session transition`() {
        val inactivityTimeoutSeconds = 30
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                sessionConfig = SessionRemoteConfig(isEnabled = true),
                userSession = UserSessionRemoteConfig(inactivityTimeoutSeconds = inactivityTimeoutSeconds),
            ),
            testCaseAction = {
                recordSession()
                clock.tick(inactivityTimeoutSeconds * 1_000L + 1L)
                unblockTimerThread()
                recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                assertDistinctUserSessions(sessions[0], sessions[1])
                assertUserSessionNumbers(
                    envelopes = sessions,
                    userSessionNumbers = listOf(1, 2),
                    sessionPartNumbers = listOf(1, 2)
                )
            },
        )
    }

    @Test
    fun `inactivity timer at exact boundary expires the user session`() {
        val inactivityTimeoutSeconds = 30
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                userSession = UserSessionRemoteConfig(inactivityTimeoutSeconds = inactivityTimeoutSeconds),
            ),
            testCaseAction = {
                recordSession()
                clock.tick(inactivityTimeoutSeconds * 1_000L)
                unblockTimerThread()
                recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                assertDistinctUserSessions(sessions[0], sessions[1])
                assertUserSessionNumbers(
                    envelopes = sessions,
                    userSessionNumbers = listOf(1, 2),
                    sessionPartNumbers = listOf(1, 2)
                )
            },
        )
    }

    @Test
    fun `max duration timer at exact boundary expires the user session`() {
        val maxDurationSeconds = 3600
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                userSession = UserSessionRemoteConfig(maxDurationSeconds = maxDurationSeconds),
            ),
            testCaseAction = {
                recordSession {
                    clock.tick(maxDurationSeconds * 1_000L)
                    unblockTimerThread()
                }
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                assertDistinctUserSessions(sessions[0], sessions[1])
                sessions[0].assertFinalPart(MAX_DURATION_REACHED)
                assertUserSessionNumbers(
                    envelopes = sessions,
                    userSessionNumbers = listOf(1, 2),
                    sessionPartNumbers = listOf(1, 2)
                )
            },
        )
    }

    @Test
    fun `manual end after max duration but before the job is processed terminates with MANUAL`() {
        val maxDurationSeconds = 3600
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                userSession = UserSessionRemoteConfig(maxDurationSeconds = maxDurationSeconds),
            ),
            testCaseAction = {
                recordSession {
                    clock.tick(maxDurationSeconds * 1_000L)
                    embrace.endUserSession()
                }
                unblockTimerThread()
                recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(3)
                assertDistinctUserSessions(sessions[0], sessions[1])
                assertSameUserSession(sessions[1], sessions[2])
                assertUserSessionNumbers(
                    envelopes = sessions,
                    userSessionNumbers = listOf(1, 2, 2)
                )
                sessions[0].assertFinalPart(MANUAL)
            },
        )
    }

    @Test
    fun `foregrounding before inactivity timeout continues the same user session`() {
        runPartsBoundaryTest(
            inactivityTimeoutSeconds = 30,
            partsGapSeconds = 29
        ) { sessions ->
            assertSameUserSession(sessions[0], sessions[1])
            assertUserSessionNumbers(
                envelopes = sessions,
                userSessionNumbers = listOf(1, 1),
                sessionPartNumbers = listOf(1, 2)
            )
        }
    }

    @Test
    fun `foregrounding at inactivity boundary creates a new user session`() {
        runPartsBoundaryTest(
            inactivityTimeoutSeconds = 60,
            partsGapSeconds = 60
        ) { sessions ->
            assertDistinctUserSessions(sessions[0], sessions[1])
            assertUserSessionNumbers(
                envelopes = sessions,
                userSessionNumbers = listOf(1, 2),
                sessionPartNumbers = listOf(1, 2)
            )
        }
    }

    @Test
    fun `foregrounding after inactivity boundary creates a new user session`() {
        runPartsBoundaryTest(
            inactivityTimeoutSeconds = 30,
            partsGapSeconds = 31
        ) { sessions ->
            assertDistinctUserSessions(sessions[0], sessions[1])
            assertUserSessionNumbers(
                envelopes = sessions,
                userSessionNumbers = listOf(1, 2),
                sessionPartNumbers = listOf(1, 2)
            )
        }
    }

    private fun runPartsBoundaryTest(
        inactivityTimeoutSeconds: Int,
        partsGapSeconds: Int = 0,
        assertions: (sessions: List<Envelope<SessionPartPayload>>) -> Unit,
    ) {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                userSession = UserSessionRemoteConfig(inactivityTimeoutSeconds = inactivityTimeoutSeconds),
            ),
            testCaseAction = {
                recordSession()
                clock.tick(partsGapSeconds.seconds.inWholeMilliseconds)
                recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                assertions(sessions)
                val reason = sessions[0].getUserSessionTerminationReason()
                if (reason != null && partsGapSeconds >= inactivityTimeoutSeconds) {
                    assertEquals(INACTIVITY, reason)
                }
            },
        )
    }

    private fun unblockTimerThread() {
        testRule.setup.getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).runCurrentlyBlocked()
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
