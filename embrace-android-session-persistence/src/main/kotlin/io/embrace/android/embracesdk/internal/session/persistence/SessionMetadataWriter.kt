package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.utils.SystemTrace

/**
 * Writes everything a session part is reconstructed from other than its spans: the identity of the
 * part, the envelope resource, and the user info.
 *
 * The file is overwritten in place. [write] is called when a session part starts, and whenever the
 * user info or envelope resource changes. The new file cannot exceed [MAX_PART_FILE_BYTES] bytes,
 * as anything bigger couldn't be read due to the limit imposed on the reader. Each write holds the
 * time it was written.
 */
class SessionMetadataWriter(
    private val target: SessionPartWriteTarget,
    private val metadataSource: () -> EnvelopeMetadata,
    private val resourceSource: () -> EnvelopeResource,
    private val envelopeVersion: String,
    private val envelopeType: String,
    private val sharedLibSymbolMappingSource: () -> Map<String, String>?,
    private val errorHandler: ErrorHandler,
) {

    /**
     * The NDK symbols injected at build time. They never change, so the message is built on the
     * first write rather than on every one. Null if no symbols were injected.
     */
    private val sharedLibSymbolMapping: SharedLibSymbolMapping? by lazy {
        sharedLibSymbolMappingSource()?.let { symbols -> SharedLibSymbolMapping(symbols = symbols) }
    }

    @Volatile
    private var lastWritten: SessionMetadata? = null

    /**
     * Writes the metadata for the active session part, replacing any metadata already on disk.
     * [envelopeMetadata] is read from the source when null.
     */
    fun write(envelopeMetadata: EnvelopeMetadata? = null): Boolean = SystemTrace.trace("mf-write-metadata") {
        errorHandler.guardSdkCode(SdkErrorType.SessionMetadataWriteFail, false) { writeImpl(envelopeMetadata) }
    }

    private fun writeImpl(envelopeMetadata: EnvelopeMetadata?): Boolean {
        val directory = target.directory ?: return false
        val partDir = target.partDir(directory, ::trackFailure) ?: return false

        val metadata = buildSessionMetadata(
            metadata = envelopeMetadata ?: metadataSource(),
            resource = resourceSource(),
            directory = directory,
            envelopeVersion = envelopeVersion,
            envelopeType = envelopeType,
            sharedLibSymbolMapping = sharedLibSymbolMapping,
        )

        // compared before the time it is written at is added, so an unchanged file is not rewritten
        if (metadata == lastWritten) {
            return true
        }

        val firstMetadataWrite = lastWritten == null
        writeAtomically(
            partDir = partDir,
            fileName = METADATA_FILE_NAME,
            maxBytes = MAX_PART_FILE_BYTES,
            counters = target.counters,
            syncImmediately = firstMetadataWrite,
        ) { stream ->
            SessionMetadata.ADAPTER.encode(stream, metadata.copy(written_at_ms = target.currentTimeMs()))
        }
        lastWritten = metadata
        return true
    }

    private fun trackFailure(exc: Throwable) {
        errorHandler.trackSdkError(SdkErrorType.SessionMetadataWriteFail, exc)
    }
}
