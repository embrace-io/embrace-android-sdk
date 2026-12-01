package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.journal.JournalReader
import io.embrace.android.embracesdk.internal.state.journal.JournalWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class StateJournalDeliveryTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `an unusable journal is tallied once however often the same launch reads its part`() {
        val counts = mutableListOf<String>()
        val delivery =
            StateJournalDelivery(JournalReader(FakeErrorHandler(throwOnSdkError = false)), StateCounter { counts.add(it) })
        val partDir = folder.newFolder("v1_1_uuid_user_part")
        File(partDir, JournalWriter.FILE_NAME).writeBytes(ByteArray(32) { 0x7F })

        assertNull(delivery.read(partDir))
        assertNull(delivery.read(partDir))

        assertEquals(listOf(StateCounter.JOURNAL_UNREAD), counts)
    }

    @Test
    fun `a part with no journal is not tallied`() {
        val counts = mutableListOf<String>()
        val delivery = StateJournalDelivery(JournalReader(FakeErrorHandler()), StateCounter { counts.add(it) })
        assertNull(delivery.read(folder.newFolder("v1_2_uuid_user_part")))
        assertEquals(emptyList<String>(), counts)
    }
}
