package io.embrace.android.embracesdk.testcases.features.state

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.testcases.features.state.TestV2StateDataSource.Companion.NAME
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Concurrent state reporting with the SDK's real background workers doing persistence and replay.
 */
@RunWith(AndroidJUnit4::class)
internal class StateConcurrencyTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR)

    @Test
    fun `parallel reporters get unique sequence numbers and consistent log stamps`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100f, pctStateCaptureV2Enabled = 100f),
            testCaseAction = {
                recordSession {
                    val testV2 = findDataSource<TestV2StateDataSource>()
                    val test = findDataSource<TestStateDataSource>()
                    val start = CountDownLatch(1)
                    val threads = (0 until THREADS).map { t ->
                        thread {
                            start.await()
                            repeat(CHANGES_PER_THREAD) { i ->
                                testV2.onStateChange("t$t-$i", clock.now())
                                if (i % 2 == 0) {
                                    test.onStateChange("t$t-$i", clock.now())
                                }
                                if (i % 5 == 0) {
                                    embrace.logInfo("log-t$t-$i")
                                }
                            }
                        }
                    }
                    start.countDown()
                    threads.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val listed = changeLog.events.orEmpty().filter { it.name?.startsWith("emb-state-") == true }
                val seqs = listed.map { checkNotNull(it.longAttribute(SEQ)) }
                assertEquals(seqs.sorted(), seqs)
                assertEquals(seqs.size, seqs.toSet().size)
                assertEquals(THREADS * CHANGES_PER_THREAD, changeLog.changesOf(NAME).size)
                assertEquals(THREADS * CHANGES_PER_THREAD / 2, changeLog.changesOf("test").size)

                val logs = getLogEnvelopes(1).flatMap { it.data.logs.orEmpty() }.filter { it.body?.startsWith("log-t") == true }
                assertEquals(THREADS * CHANGES_PER_THREAD / 5, logs.size)
                logs.forEach { log -> assertEquals(log.body, changeLog.valuesAt(checkNotNull(log.seq())), log.packedValues()) }
            },
        )
    }

    private companion object {
        const val SEQ = "emb.app.state.seq"
        const val THREADS = 4
        const val CHANGES_PER_THREAD = 50
    }
}
