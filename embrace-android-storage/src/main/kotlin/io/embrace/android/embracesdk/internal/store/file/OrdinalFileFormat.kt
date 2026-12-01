package io.embrace.android.embracesdk.internal.store.file

import io.embrace.android.embracesdk.internal.store.Ordinal
import okio.BufferedSink
import okio.FileHandle
import okio.IOException
import okio.buffer

/**
 * Big-endian `ordinals.bin`: `ORDS` magic, version, then one int per slot, [UNSET] if unset.
 * Newer versions may only append slots.
 */
internal object OrdinalFileFormat {
    private const val MAGIC = 0x4F524453 // "ORDS"
    private const val VERSION = 1
    private const val HEADER_BYTES = 8
    const val UNSET = -1

    private val SLOT_COUNT = Ordinal.entries.maxOf(::slotIndex) + 1
    val MAPPED_BYTES = HEADER_BYTES + SLOT_COUNT * Int.SIZE_BYTES

    fun slotOffset(ordinal: Ordinal): Int = HEADER_BYTES + slotIndex(ordinal) * Int.SIZE_BYTES

    fun write(sink: BufferedSink, initial: Map<Ordinal, Int>) {
        require(Ordinal.UserSession !in initial) { "USER_SESSION shares SESSION's slot" }
        val slots = IntArray(SLOT_COUNT) { UNSET }
        initial.forEach { (ordinal, value) -> slots[slotIndex(ordinal)] = value }
        sink.writeInt(MAGIC)
        sink.writeInt(VERSION)
        slots.forEach(sink::writeInt)
    }

    /**
     * Validates the header and pads missing or partial slots with [UNSET] so [MAPPED_BYTES] can be mapped. Never
     * truncates.
     */
    @Throws(IOException::class)
    fun prepare(handle: FileHandle) {
        val size = handle.size()
        val problem = if (size < HEADER_BYTES) {
            "Truncated header: $size bytes"
        } else {
            handle.source().buffer().use { header ->
                val magic = header.readInt()
                val version = header.readInt()
                when {
                    magic != MAGIC -> "Bad magic: $magic"
                    version < VERSION -> "Unsupported version: $version"
                    else -> null
                }
            }
        }
        if (problem != null) {
            throw IOException(problem)
        }
        val knownSlots = ((size - HEADER_BYTES) / Int.SIZE_BYTES).toInt()
        if (knownSlots < SLOT_COUNT) {
            handle.sink((HEADER_BYTES + knownSlots * Int.SIZE_BYTES).toLong()).buffer().use { sink ->
                repeat(SLOT_COUNT - knownSlots) { sink.writeInt(UNSET) }
            }
        }
    }

    /**
     * Slot indices are the file format. Never reorder or reuse; prefer appending new ones.
     */
    private fun slotIndex(ordinal: Ordinal): Int = when (ordinal) {
        Ordinal.Crash -> 0
        Ordinal.NativeCrash -> 1
        Ordinal.AeiCrash -> 2
        Ordinal.Session, Ordinal.UserSession -> 3
        Ordinal.SessionPart -> 4
        Ordinal.AppVersionStartup -> 5
    }
}
