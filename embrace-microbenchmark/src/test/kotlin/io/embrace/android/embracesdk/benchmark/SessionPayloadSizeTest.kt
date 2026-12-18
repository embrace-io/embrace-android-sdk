package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.benchmark.SessionPayloadSizeTest.PersistenceMethod.MULTI_FILE
import io.embrace.android.embracesdk.benchmark.SessionPayloadSizeTest.PersistenceMethod.SINGLE_FILE
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollup
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.zip.GZIPOutputStream
import kotlin.math.abs

/**
 * Guards what a session costs on disk, for each session size in each of the two persistence
 * formats. Baselines are kept per [OtelSdkMode] because the two implementations order span
 * attributes differently, which changes how well the single-file payload compresses.
 */
@RunWith(Parameterized::class)
internal class SessionPayloadSizeTest(
    private val size: SessionSize,
    private val persistenceMethod: PersistenceMethod,
    private val otelSdkMode: OtelSdkMode,
) {

    enum class SessionSize(val completedSpanCount: Int) {
        SMALL(10),
        MEDIUM(100),
        LARGE(1000),
    }

    enum class PersistenceMethod { SINGLE_FILE, MULTI_FILE }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val fixture by lazy {
        SimpleSessionFixture(size.completedSpanCount, useKotlinSdk = otelSdkMode.useKotlinSdk)
    }

    @Test
    fun `the session is the expected size on disk`() {
        val measured = when (persistenceMethod) {
            MULTI_FILE -> measureSessionPart()
            SINGLE_FILE -> measureSingleFile()
        }

        val changed = measured.filterNot { (name, size) -> size matches expected(name) }
        if (changed.isNotEmpty()) {
            fail(
                changed.entries.joinToString(
                    prefix = "$size $persistenceMethod $otelSdkMode payload size changed:\n",
                    separator = "\n",
                ) { (name, bytes) -> "  $name was $bytes, expected ${expected(name)}" } +
                    measured.entries.joinToString(
                        prefix = "\n\nIf that is expected, update these baselines to:\n",
                        separator = "\n",
                    ) { (name, bytes) -> """  "${key(name)}" to ${bytes}L,""" },
            )
        }
    }

    /**
     * Persists the fixture through the production writers, so the files measured are the ones the
     * SDK would actually leave behind.
     */
    private fun measureSessionPart(): Map<String, Long> {
        val errorHandler = FakeErrorHandler(throwOnSdkError = true)
        val sessionsDir = tempFolder.newFolder("embrace_sessions")
        val partDir = File(sessionsDir, fixture.directory.dirName).apply { mkdirs() }
        val target = SessionPartWriteTarget(lazy { sessionsDir }, FakeClock()) { fixture.directory }

        SessionMetadataWriter(
            target = target,
            metadataSource = { fixture.metadata },
            resourceSource = { fixture.resource },
            envelopeVersion = fixture.envelopeVersion,
            envelopeType = fixture.envelopeType,
            sharedLibSymbolMappingSource = { null },
            errorHandler = errorHandler,
        ).write()
        SpanSnapshotsWriter(target, errorHandler).write(fixture.spanSnapshots)
        // the session span is logged as a completed span once it ends
        with(CompletedSpansWriter(target, errorHandler, SpanRollup(emptyList(), errorHandler))) {
            write(fixture.completedSpans + fixture.sessionSpan)
            close()
        }
        assertEquals(PART_FILE_NAMES.sorted(), partDir.list()?.sorted())
        val sizes = PART_FILE_NAMES.associateWith { size(File(partDir, it)) }
        return sizes + (MULTI_FILE_BLOCKS to sizes.values.sumOf(::blockCost))
    }

    private fun measureSingleFile(): Map<String, Long> {
        val file = File(tempFolder.root, SINGLE_FILE_NAME).apply {
            EmbraceSerializer().toJson(fixture.envelope, Envelope.sessionEnvelopeSerializer, GZIPOutputStream(outputStream()))
        }
        val bytes = size(file)
        return mapOf(SINGLE_FILE_NAME to bytes, SINGLE_FILE_BLOCKS to blockCost(bytes))
    }

    private fun expected(name: String): Long = EXPECTED.getValue(key(name))

    private fun key(name: String): String = "$size $otelSdkMode $name"

    private fun size(file: File): Long {
        assertTrue("${file.name} was not written", file.isFile)
        return file.length()
    }

    /**
     * The space a file of [bytes] takes up on a filesystem that allocates 4Kb blocks.
     */
    private fun blockCost(bytes: Long): Long = ((bytes + BLOCK_BYTES - 1) / BLOCK_BYTES) * BLOCK_BYTES

    private infix fun Long.matches(expected: Long): Boolean =
        abs(this - expected) <= maxOf(expected / 100, MIN_TOLERANCE_BYTES)

    companion object {

        @JvmStatic
        @Parameterized.Parameters(name = "{0} session, {1}, {2}")
        fun parameters(): List<Array<Any>> = SessionSize.entries.flatMap { size ->
            PersistenceMethod.entries.flatMap { format ->
                OtelSdkMode.entries.map { mode -> arrayOf(size, format, mode) }
            }
        }

        private const val BLOCK_BYTES = 4096L
        private const val MIN_TOLERANCE_BYTES = 32L
        private const val SINGLE_FILE_NAME = "session.json.gz"
        private const val MULTI_FILE_BLOCKS = "multi-file blocks"
        private const val SINGLE_FILE_BLOCKS = "single-file blocks"

        private val PART_FILE_NAMES = listOf(
            "metadata.pb",
            "span_snapshots.pb",
            "completed_spans.pb",
        )

        private val EXPECTED = mapOf(
            "SMALL COMPAT metadata.pb" to 357L,
            "SMALL COMPAT span_snapshots.pb" to 805L,
            "SMALL COMPAT completed_spans.pb" to 4748L,
            "SMALL COMPAT multi-file blocks" to 16384L,
            "SMALL COMPAT session.json.gz" to 1505L,
            "SMALL COMPAT single-file blocks" to 4096L,

            "SMALL REGULAR metadata.pb" to 357L,
            "SMALL REGULAR span_snapshots.pb" to 805L,
            "SMALL REGULAR completed_spans.pb" to 4748L,
            "SMALL REGULAR multi-file blocks" to 16384L,
            "SMALL REGULAR session.json.gz" to 1505L,
            "SMALL REGULAR single-file blocks" to 4096L,

            "MEDIUM COMPAT metadata.pb" to 357L,
            "MEDIUM COMPAT span_snapshots.pb" to 805L,
            "MEDIUM COMPAT completed_spans.pb" to 46058L,
            "MEDIUM COMPAT multi-file blocks" to 57344L,
            "MEDIUM COMPAT session.json.gz" to 6875L,
            "MEDIUM COMPAT single-file blocks" to 8192L,

            "MEDIUM REGULAR metadata.pb" to 357L,
            "MEDIUM REGULAR span_snapshots.pb" to 805L,
            "MEDIUM REGULAR completed_spans.pb" to 46058L,
            "MEDIUM REGULAR multi-file blocks" to 57344L,
            "MEDIUM REGULAR session.json.gz" to 6875L,
            "MEDIUM REGULAR single-file blocks" to 8192L,

            "LARGE COMPAT metadata.pb" to 357L,
            "LARGE COMPAT span_snapshots.pb" to 805L,
            "LARGE COMPAT completed_spans.pb" to 466358L,
            "LARGE COMPAT multi-file blocks" to 475136L,
            "LARGE COMPAT session.json.gz" to 59440L,
            "LARGE COMPAT single-file blocks" to 61440L,

            "LARGE REGULAR metadata.pb" to 357L,
            "LARGE REGULAR span_snapshots.pb" to 805L,
            "LARGE REGULAR completed_spans.pb" to 466358L,
            "LARGE REGULAR multi-file blocks" to 475136L,
            "LARGE REGULAR session.json.gz" to 59440L,
            "LARGE REGULAR single-file blocks" to 61440L,
        )
    }
}
