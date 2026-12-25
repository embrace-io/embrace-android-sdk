package io.embrace.android.embracesdk.testcases.session

import io.embrace.android.embracesdk.assertions.assertMatches
import io.embrace.android.embracesdk.assertions.assertNoPreviousSessionPart
import io.embrace.android.embracesdk.assertions.assertPreviousSessionPart
import io.embrace.android.embracesdk.assertions.findLinkOfType
import io.embrace.android.embracesdk.assertions.findLinksOfType
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.assertions.hasLinkToEmbraceSpan
import io.embrace.android.embracesdk.assertions.hasSpanSnapshotsOfType
import io.embrace.android.embracesdk.assertions.isLinkedToSpan
import io.embrace.android.embracesdk.assertions.waitUntilConditionMet
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.LinkType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.resolved.BreadcrumbConfig
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.LifeEventType
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.semconv.EmbAppAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Asserts the shape and structure of session part payloads: device/app envelope attributes, span links,
 * session validity, life-event types, and part sequencing.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class SessionPartPayloadTest(
    private val otelSdkMode: OtelSdkMode,
) {
    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `device and app attributes are present in session envelope`() {
        testRule.runTest(
            testCaseAction = {
                recordSession()

            },
            assertAction = {
                with(getSingleSessionEnvelope()) {
                    assertEquals("spans", type)
                    with(checkNotNull(resource)) {
                        assertTrue(checkNotNull(appVersion).isNotBlank())
                        assertTrue(checkNotNull(sdkVersion).isNotBlank())
                        assertTrue(checkNotNull(osVersion).isNotBlank())
                        assertTrue(checkNotNull(osName).isNotBlank())
                        assertTrue(checkNotNull(deviceModel).isNotBlank())
                        assertEquals(AppFramework.Native, appFramework)
                    }
                    assertTrue(getUserSessionId().isNotBlank())
                }
            }
        )
    }

    @Test
    fun `there is always a valid session when background activity is enabled`() {
        val ids = mutableListOf<String?>()

        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = true)),
            testCaseAction = {
                recordSession {
                    ids.add(embrace.currentUserSessionId)
                }
                ids.add(embrace.currentUserSessionId)
                recordSession {
                    ids.add(embrace.currentUserSessionId)
                }
            },
            assertAction = {
                ids.forEach {
                    assertFalse(it.isNullOrBlank())
                }
            }
        )
    }

    @Test
    fun `session part span event limits do not affect logging maximum breadcrumbs`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    repeat(101) {
                        embrace.addBreadcrumb("breadcrumb $it")
                    }
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                assertEquals(100, session.getSessionPartSpan()?.events?.size)
            }
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun `correct span links created when a span ends`() {
        testRule.runTest(
            testCaseAction = {
                val startInSessionEndInBackground = checkNotNull(embrace.createSpan("startInSessionEndInBackground"))
                val startAndEndInDifferentSessions = checkNotNull(embrace.createSpan("startAndEndInDifferentSessions"))
                recordSession {
                    embrace.recordSpan("startAndEndInSession") {
                        assertTrue(startInSessionEndInBackground.start())
                        assertTrue(startAndEndInDifferentSessions.start())
                    }
                }
                assertTrue(startInSessionEndInBackground.end())
                recordSession {
                    assertTrue(startAndEndInDifferentSessions.end())
                }
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                val firstSession = sessions[0]
                val secondSession = sessions[1]
                val firstSessionPartSpan = checkNotNull(firstSession.getSessionPartSpan())
                val startAndEndInSession = checkNotNull(firstSession.data.spans?.single { it.name == "startAndEndInSession"})

                assertTrue(firstSessionPartSpan.hasLinkToEmbraceSpan(startAndEndInSession, LinkType.EndedIn))
                assertFalse(firstSessionPartSpan.hasLinkToEmbraceSpan(firstSessionPartSpan, LinkType.EndedIn))
                assertTrue(startAndEndInSession.hasLinkToEmbraceSpan(firstSessionPartSpan, LinkType.EndSessionPart))

                val secondSessionPartSpan = checkNotNull(secondSession.getSessionPartSpan())
                val startInSessionEndInBackground =
                    checkNotNull(secondSession.data.spans?.single { it.name == "startInSessionEndInBackground"})
                val startAndEndInDifferentSessions =
                    checkNotNull(secondSession.data.spans?.single { it.name == "startAndEndInDifferentSessions"})
                assertTrue(secondSessionPartSpan.hasLinkToEmbraceSpan(startAndEndInDifferentSessions, LinkType.EndedIn))
                assertFalse(secondSessionPartSpan.hasLinkToEmbraceSpan(secondSessionPartSpan, LinkType.EndedIn))
                assertTrue(startAndEndInDifferentSessions.hasLinkToEmbraceSpan(secondSessionPartSpan, LinkType.EndSessionPart))
                assertEquals(0, startInSessionEndInBackground.links?.size)

                val endedIn = checkNotNull(
                    firstSessionPartSpan.findLinksOfType(LinkType.EndedIn)?.single { it.isLinkedToSpan(startAndEndInSession, false) }
                )
                val endedInAttrs = checkNotNull(endedIn.attributes)
                assertEquals(firstSession.getSessionPartId(), endedInAttrs.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID))
                assertEquals(firstSession.getUserSessionId(), endedInAttrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
                val previousAttrs = checkNotNull(secondSessionPartSpan.findLinkOfType(LinkType.PreviousSessionPart).attributes)
                assertEquals(firstSession.getSessionPartId(), previousAttrs.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID))
                assertEquals(firstSession.getUserSessionId(), previousAttrs.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
            }
        )
    }

    @Test
    fun `spans and breadcrumbs recorded on other threads across part boundaries keep each part consistent`() {
        val stop = AtomicBoolean(false)
        val iterations = AtomicInteger(0)
        val workerErrors = CopyOnWriteArrayList<Throwable>()
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(100f)),
            testCaseAction = {
                val workers = List(WORKER_COUNT) { worker ->
                    thread {
                        var i = 0
                        // runs until stopped, however slowly the test thread moves through the parts
                        while (!stop.get()) {
                            runCatching {
                                embrace.startSpan("$WORKER_PREFIX$worker-$i").end()
                                embrace.addBreadcrumb("$WORKER_PREFIX$worker-$i")
                            }.onFailure(workerErrors::add)
                            i++
                            iterations.incrementAndGet()
                            Thread.sleep(1)
                        }
                    }
                }
                try {
                    repeat(PART_COUNT) {
                        recordSession {
                            // the workers keep running while this part ends and the next starts
                            val target = iterations.get() + WORKER_COUNT * ITERATIONS_PER_PART
                            waitUntilConditionMet(waitTimeMs = 10_000, dataProvider = { iterations.get() }, condition = { it >= target })
                            clock.tick(100)
                        }
                    }
                } finally {
                    stop.set(true)
                    workers.forEach(Thread::join)
                }
                // delivers the background part the workers stopped in, so every part a worker span links to is delivered
                recordSession()
            },
            assertAction = {
                assertEquals(emptyList<Throwable>(), workerErrors)
                val foreground = getSessionEnvelopes(PART_COUNT + 1).take(PART_COUNT)
                getSessionEnvelopes(PART_COUNT + 1, ProcessState.Background)
                foreground.forEach { part ->
                    assertTrue(part.data.spans.orEmpty().any { it.name.orEmpty().startsWith(WORKER_PREFIX) })
                }
                val parts = getAllSessionEnvelopes()
                val partIds = parts.map { it.getSessionPartId() }.toSet()
                val workerSpans = parts.flatMap { part -> part.data.spans.orEmpty().filter { it.name.orEmpty().startsWith(WORKER_PREFIX) } }
                assertEquals(workerSpans.size, workerSpans.map { it.spanId }.toSet().size)
                workerSpans.forEach { span ->
                    val links = span.findLinksOfType(LinkType.EndSessionPart).orEmpty()
                    assertTrue(links.size <= 1)
                    links.forEach { assertTrue(it.attributes?.findAttributeValue(EmbSessionAttributes.EMB_SESSION_PART_ID) in partIds) }
                }
                parts.forEach { part ->
                    val sessionPartSpan = part.findSessionPartSpan()
                    val breadcrumbs = sessionPartSpan.events.orEmpty().count { it.hasEmbraceAttribute(EmbType.System.Breadcrumb) }
                    assertTrue(breadcrumbs <= BreadcrumbConfig.DEFAULT_LIMIT)
                }
            }
        )
    }

    @Test
    fun `stateful session records correct life-event start and end types with distinct part ids`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    embrace.addBreadcrumb("Hello, World!")
                }

                // capture another session
                recordSession()
            },
            assertAction = {
                // verify first session
                val messages = getSessionEnvelopes(2)
                val first = messages[0]
                first.findSessionPartSpan().attributes?.assertMatches(mapOf(
                    EmbSessionAttributes.EMB_SESSION_START_TYPE to LifeEventType.State.name.lowercase(Locale.ENGLISH),
                    EmbSessionAttributes.EMB_SESSION_END_TYPE to LifeEventType.State.name.lowercase(Locale.ENGLISH),
                    EmbSessionAttributes.EMB_ERROR_LOG_COUNT to 0
                ))

                assertFalse(first.hasSpanSnapshotsOfType(EmbType.Ux.Session))

                // verify second session
                val second = messages[1]
                assertNotEquals(first.getSessionPartId(), second.getSessionPartId())
            }
        )
    }

    @Test
    fun `session metadata are recorded correctly when background sessions enabled`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(100f)),
            testCaseAction = {
                recordSession()
                recordSession()
                recordSession()
            },
            assertAction = {
                val bas = getSessionEnvelopes(expectedSize = 3, state = ProcessState.Background)
                val sessions = getSessionEnvelopes(3)
                val firstBa = bas[0]
                val secondBa = bas[1]
                val thirdBa = bas[2]
                val firstSession = sessions[0]
                val secondSession = sessions[1]
                val thirdSession = sessions[2]

                val firstBaSessionPartSpan = firstBa.getValidatedSessionPartSpan()

                val firstSessionPartSpan = firstSession.getValidatedSessionPartSpan(
                    previousSessionPartSpan = firstBaSessionPartSpan,
                    previousSessionPartId = firstBa.getSessionPartId()
                )

                val secondBaSessionPartSpan = secondBa.getValidatedSessionPartSpan(
                    isColdStart = false,
                    previousSessionPartSpan = firstSessionPartSpan,
                    previousSessionPartId = firstSession.getSessionPartId()
                )

                val secondSessionPartSpan = secondSession.getValidatedSessionPartSpan(
                    isColdStart = false,
                    previousSessionPartSpan = secondBaSessionPartSpan,
                    previousSessionPartId = secondBa.getSessionPartId()
                )

                val thirdBaSessionPartSpan = thirdBa.getValidatedSessionPartSpan(
                    isColdStart = false,
                    previousSessionPartSpan = secondSessionPartSpan,
                    previousSessionPartId = secondSession.getSessionPartId()
                )

                thirdSession.getValidatedSessionPartSpan(
                    isColdStart = false,
                    previousSessionPartSpan = thirdBaSessionPartSpan,
                    previousSessionPartId = thirdBa.getSessionPartId()
                )
            }
        )
    }

    @Test
    fun `session metadata are recorded correctly when background sessions disabled`() {
        testRule.runTest(
            testCaseAction = {
                recordSession()
                recordSession()
                recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(3)
                val first = sessions[0]
                val second = sessions[1]
                val third = sessions[2]

                val firstSessionPartSpan = first.getValidatedSessionPartSpan()

                val secondSessionPartSpan = second.getValidatedSessionPartSpan(
                    isColdStart = false,
                    previousSessionPartSpan = firstSessionPartSpan,
                    previousSessionPartId = first.getSessionPartId()
                )

                third.getValidatedSessionPartSpan(
                    isColdStart = false,
                    previousSessionPartSpan = secondSessionPartSpan,
                    previousSessionPartId = second.getSessionPartId()
                )
            }
        )
    }

    private fun Envelope<SessionPartPayload>.getValidatedSessionPartSpan(
        isColdStart: Boolean = true,
        previousSessionPartSpan: Span? = null,
        previousSessionPartId: String? = null,
    ): Span {
        val sessionPartSpan = findSessionPartSpan()
        assertFalse(hasSpanSnapshotsOfType(EmbType.Ux.Session))
        with(sessionPartSpan) {
            checkNotNull(attributes).assertMatches(
                mapOf(
                    EmbSessionAttributes.EMB_COLD_START to isColdStart
                )
            )

            val startupCounter = checkNotNull(attributes).findAttributeValue(EmbAppAttributes.EMB_APP_VERSION_STARTUP_COUNTER)
            if (isColdStart) {
                assertEquals("1", startupCounter)
            } else {
                assertNull(startupCounter)
            }

            if (previousSessionPartSpan != null && previousSessionPartId != null) {
                assertPreviousSessionPart(previousSessionPartSpan, previousSessionPartId)
            } else {
                assertNoPreviousSessionPart()
            }
        }
        return sessionPartSpan
    }

    internal companion object {
        private const val WORKER_COUNT = 4
        private const val ITERATIONS_PER_PART = 25
        private const val PART_COUNT = 5
        private const val WORKER_PREFIX = "worker-"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
