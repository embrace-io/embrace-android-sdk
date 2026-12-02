package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import java.io.File

/**
 * One session part's folder on disk, as the part writer lays it out, for writers and readers to work in.
 */
internal class BenchmarkPartFolder(
    val sessionsDir: File,
    clock: Clock,
    index: Int,
    sessionPartId: String = PART_ID,
) {

    val directory: SessionPartDirectory = SessionPartDirectory(
        timestamp = FOLDER_TIME_MS + index,
        uuid = "9d1e7c22-0f5b-4a63-8c2e-6b7d4f1a${index.toString().padStart(4, '0')}",
        userSessionId = USER_SESSION_ID,
        sessionPartId = sessionPartId,
    )

    val dir: File = File(sessionsDir, directory.dirName).apply { mkdirs() }

    val target: SessionPartWriteTarget = SessionPartWriteTarget(lazy { sessionsDir }, clock) { directory }

    fun delete() {
        dir.deleteRecursively()
    }

    companion object {
        const val PART_ID: String = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11"
        const val USER_SESSION_ID: String = "4f3c9a7d0b8e5f2a4c116c9b1f2ec1d3"
        private const val FOLDER_TIME_MS = 1_726_739_283_136L
    }
}
