package io.embrace.android.embracesdk.testcases.features.state.support

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.journal.ReadStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalReader
import io.embrace.android.embracesdk.internal.storage.SdkDir
import java.io.File

/**
 * The session parts and their state journals as they are on disk. The application context is read at call time because
 * Robolectric only has one once a test is running.
 */
internal class StateJournalFiles {

    /**
     * The directories of the session parts on disk, oldest first.
     */
    fun partDirectories(): List<File> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sessionsDir = testSdkStorage(context).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()
        return (sessionsDir.list() ?: emptyArray())
            .mapNotNull(SessionPartDirectory::fromDirName)
            .sortedWith(SessionPartDirectory.comparator)
            .map { File(sessionsDir, it.dirName) }
    }

    fun journalFileIn(partDirectory: File): File = File(partDirectory, "state_journal.pb")

    fun readJournalIn(partDirectory: File): ReadStateJournal = StateJournalReader().read(partDirectory)
}
