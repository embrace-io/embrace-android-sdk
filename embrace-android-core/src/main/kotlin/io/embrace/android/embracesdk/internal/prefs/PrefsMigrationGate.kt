package io.embrace.android.embracesdk.internal.prefs

import io.embrace.android.embracesdk.internal.prefs.PrefsMigrationPhase.Abandoned
import io.embrace.android.embracesdk.internal.prefs.PrefsMigrationPhase.Adopted
import io.embrace.android.embracesdk.internal.prefs.PrefsMigrationPhase.Committed
import io.embrace.android.embracesdk.internal.prefs.PrefsMigrationPhase.Committing
import io.embrace.android.embracesdk.internal.prefs.PrefsMigrationPhase.Decoding
import io.embrace.android.embracesdk.internal.store.file.MmapOrdinalStore
import io.embrace.android.embracesdk.internal.store.file.WriteBarrier

/**
 * Orders the prefs migration's writes against the install-state stores, which may give up waiting for it. The migrator
 * writes the install state only inside [commit], and [writes] holds the stores' own writes until then. [settle] never
 * waits on the migrator's writes.
 */
class PrefsMigrationGate {

    val writes: WriteBarrier = WriteBarrier()

    private val lock = Any()
    private var phase = Decoding

    /**
     * The state the stores start from, or null if they read their files. Read it after [settle].
     */
    var migrated: MigratedInstallState? = null
        get() = synchronized(lock) { field }
        private set

    /**
     * The staged ordinals, already mapped, which the ordinal store uses instead of `ordinals.bin`.
     */
    var ordinals: MmapOrdinalStore? = null
        get() = synchronized(lock) { field }
        private set

    /**
     * Runs [write] unless the stores have already settled, and returns whether it ran.
     * [write] writes [decoded], which is null if there was nothing to migrate or the ordinals couldn't be staged,
     * commits [staged] if it can, and returns false if it started the install fresh instead.
     */
    fun commit(decoded: MigratedInstallState?, staged: MmapOrdinalStore?, write: () -> Boolean): Boolean {
        val begun = synchronized(lock) {
            (phase == Decoding).also {
                if (it) {
                    migrated = decoded
                    ordinals = staged
                    phase = Committing
                }
            }
        }
        if (!begun) {
            return false
        }
        var written = false
        try {
            written = write()
        } finally {
            finish(written)
        }
        return true
    }

    /**
     * Abandons a migration that is still decoding, or adopts the decoded state, if any, of one that is writing. Returns
     * [Abandoned], [Adopted] or [Committed].
     */
    fun settle(): PrefsMigrationPhase {
        val settled = synchronized(lock) {
            phase = when (phase) {
                Decoding -> Abandoned
                Committing -> Adopted
                else -> phase
            }
            phase
        }
        if (settled == Abandoned) {
            writes.open()
        }
        return settled
    }

    private fun finish(written: Boolean) {
        val open = synchronized(lock) {
            val adopted = phase == Adopted && ordinals != null
            if (!adopted && !written) {
                migrated = null
                ordinals = null
            }
            phase = Committed
            written || !adopted
        }
        if (open) {
            writes.open()
        }
    }
}
