package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.storage.SdkDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks that the orphan sweeper's allow-lists in embrace-android-storage accept every name the telemetry writers
 * produce, so a change to either writer's format can't silently sweep live telemetry.
 */
internal class SweptEntryNamesTest {

    private val payloadDirs = listOf(
        SdkDir.TelemetryReady,
        SdkDir.TelemetryPendingSnapshots,
        SdkDir.TelemetryPendingNativeCrashes,
        SdkDir.TelemetryLogEnvelopes,
    )

    @Test
    fun `every payload filename is allowed`() {
        val names = SupportedEnvelopeType.entries.flatMap { envelopeType ->
            PayloadType.entries.flatMap { payloadType ->
                listOf("", "user").flatMap { userSessionId ->
                    listOf(true, false).map { complete ->
                        StoredTelemetryMetadata(
                            timestamp = 1_700_000_000_000,
                            uuid = "uuid",
                            processIdentifier = "pid",
                            envelopeType = envelopeType,
                            complete = complete,
                            payloadType = payloadType,
                            userSessionId = userSessionId,
                            sessionPartId = userSessionId,
                        ).filename
                    }
                }
            }
        }
        names.forEach { name ->
            assertTrue(StoredTelemetryMetadata.fromFilename(name).isSuccess)
            payloadDirs.forEach { dir ->
                assertTrue("$name rejected in $dir", dir.allowedEntries(listOf(name)))
            }
        }
    }

    @Test
    fun `a payload filename is allowed only if it parses`() {
        val valid = listOf("p1", "1700000000000", "uuid", "pid", "true", "session", "none", "none", "v2.json")
        val replacements = mapOf(
            0 to (0..9).map { "p$it" } + listOf("", "1", "P1"),
            1 to listOf("", "notanumber", "-1", "1.5"),
            4 to listOf("", "yes", "TRUE", "false"),
        )
        val names = replacements.flatMap { (index, tokens) ->
            tokens.map { token -> valid.toMutableList().apply { set(index, token) }.joinToString("_") }
        }
        names.forEach { name ->
            val parses = StoredTelemetryMetadata.fromFilename(name).isSuccess
            payloadDirs.forEach { dir ->
                assertEquals("$name in $dir", parses, dir.allowedEntries(listOf(name)))
            }
        }
    }

    @Test
    fun `a session part dir is allowed only if it parses`() {
        val allowed = SdkDir.TelemetryPendingSessionParts.allowedEntries
        listOf(
            "v1_1700000000000_uuid_none_none",
            "v1_notanumber_uuid_none_none",
            "v1__uuid_none_none",
            "v1_1700000000000__none_none",
            "v2_1700000000000_uuid_none_none",
        ).forEach { dirName ->
            assertEquals(dirName, SessionPartDirectory.fromDirName(dirName) != null, allowed(listOf(dirName)))
        }
    }

    @Test
    fun `every session part dir and file is allowed`() {
        SessionPartDirectoryVersion.entries.forEach { version ->
            listOf("", "user").forEach { id ->
                val dirName = SessionPartDirectory(1_700_000_000_000, "uuid", id, id, version).dirName
                val allowed = SdkDir.TelemetryPendingSessionParts.allowedEntries
                assertTrue("$dirName rejected", allowed(listOf(dirName)))
                SessionPartFile.entries.forEach { file ->
                    assertTrue("${file.fileName} rejected", allowed(listOf(dirName, file.fileName)))
                }
            }
        }
    }
}
