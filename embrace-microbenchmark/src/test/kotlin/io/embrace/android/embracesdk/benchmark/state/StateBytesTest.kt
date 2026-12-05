package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.payload.Span
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Byte sizes of v2's journal records and payload output for 3 and 10 states; results go to the module's build folder.
 */
internal class StateBytesTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    @Test
    fun `change record size is independent of the state count`() {
        val (three, ten) = listOf(3, 10).map { measure(it) }
        File("build/state-benchmarks").apply { mkdirs() }.resolve("bytes.txt")
            .writeText(listOf(three, ten).joinToString("\n", postfix = "\n"))

        assertEquals(three.changeBytes, ten.changeBytes)
    }

    private fun measure(states: Int): Bytes {
        val dir = tempFolder.newFolder("states-$states")
        return StateBenchmarkFixture(states, v2 = true, JournalWorkerMode.INLINE, dir).use { fixture ->
            val journal = fixture.journals.single()
            val opening = journal.length()
            fixture.report(0, "value-x")
            val change = journal.length() - opening
            repeat(states * CHANGES_PER_STATE - 1) { fixture.report(it % states, "value-$it") }
            val beforeClose = journal.length()
            fixture.preparePart()
            fixture.changePart()
            val close = journal.length() - beforeClose
            val changeLog = checkNotNull(fixture.readBack(journal))
            val noChanges = changeLog.copy(events = emptyList())
            val changeLogBytes = json(changeLog)
            val emptyChangeLogBytes = json(noChanges)
            Bytes(
                states = states,
                openingBytes = opening,
                changeBytes = change,
                closeBytes = close,
                journalBytes = journal.length(),
                changeLogBytes = changeLogBytes,
                changeLogBytesPerChange = (changeLogBytes - emptyChangeLogBytes) / (states * CHANGES_PER_STATE),
                packedStampChars = checkNotNull(fixture.currentPacked()).length,
            )
        }
    }

    private fun json(span: Span): Int = TestPlatformSerializer().toJson(span, Span.serializer()).toByteArray().size

    private data class Bytes(
        val states: Int,
        val openingBytes: Long,
        val changeBytes: Long,
        val closeBytes: Long,
        val journalBytes: Long,
        val changeLogBytes: Int,
        val changeLogBytesPerChange: Int,
        val packedStampChars: Int,
    )

    private companion object {
        const val CHANGES_PER_STATE = 5
    }
}
