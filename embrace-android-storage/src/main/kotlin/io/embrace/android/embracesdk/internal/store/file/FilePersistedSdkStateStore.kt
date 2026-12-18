package io.embrace.android.embracesdk.internal.store.file

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.storage.writeAtomically
import io.embrace.android.embracesdk.internal.store.PersistedSdkState
import io.embrace.android.embracesdk.internal.store.PersistedSdkStateEditor
import io.embrace.android.embracesdk.internal.store.PersistedSdkStateStore
import io.embrace.android.embracesdk.internal.store.edit
import io.embrace.android.embracesdk.internal.utils.SystemTrace
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okio.FileSystem
import okio.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A [PersistedSdkStateStore] backed by the file at [path], whose parent directory must exist. The file is read on
 * first access. Updates made before the next background write are written together, unless [writeSoon] writes them
 * first. A missing or unreadable file reads as empty state with a new device ID and install timestamp.
 *
 * Writes aren't fsynced, so they survive the process dying but a power cut can lose the file, device ID included.
 *
 * If [initial] is given, the store starts from it instead of reading the file, which holds it or will by the time
 * [writes] opens. Background writes wait for [writes] to open, and [flush] writes nothing until it does.
 */
class FilePersistedSdkStateStore(
    private val fileSystem: FileSystem,
    private val path: Path,
    private val worker: BackgroundWorker,
    private val errorHandler: ErrorHandler,
    private val clock: Clock,
    private val uuidSource: UuidSource,
    initial: PersistedSdkState? = null,
    private val writes: WriteBarrier = WriteBarrier(open = true),
) : PersistedSdkStateStore {

    private val lock = Any()
    private val writeLock = Any()
    private val soonLock = Any()
    private val scheduled = AtomicBoolean(false)
    private val soonQueued = AtomicBoolean(false)
    private val unwritten = AtomicBoolean(false)
    private val firstWrite = AtomicBoolean(true)

    @Volatile
    private var current: PersistedSdkState? = initial
    private var base = initial?.toProto(PersistedSdkStateProto()) ?: PersistedSdkStateProto()

    override fun snapshot(): PersistedSdkState = current ?: synchronized(lock) {
        current ?: load().also {
            current = it
            // scheduled once the state is set, as a worker that runs inline would otherwise load it again
            if (base.device_id == null || base.install_timestamp_ms == null) {
                scheduleWrite()
            }
        }
    }

    override fun update(action: PersistedSdkStateEditor.() -> Unit): PersistedSdkState =
        synchronized(lock) { snapshot().edit(action).also { current = it } }.also { scheduleWrite() }

    private fun load(): PersistedSdkState = SystemTrace.trace("persisted-sdk-state-load") {
        base = errorHandler.guardSdkCode(SdkErrorType.PersistedSdkStateLoadFail, null) {
            if (fileSystem.exists(path)) fileSystem.read(path) { PersistedSdkStateCodec.decode(this) } else null
        } ?: PersistedSdkStateProto()
        base.toPersistedSdkState(base.device_id ?: uuidSource.createUuid(), base.install_timestamp_ms ?: clock.now())
    }

    private fun scheduleWrite() {
        unwritten.set(true)
        if (scheduled.compareAndSet(false, true)) {
            val delayMs = if (firstWrite.getAndSet(false)) 0L else WRITE_DELAY_MS
            writes.runWhenOpen { worker.schedule<Unit>(::writeScheduled, delayMs, TimeUnit.MILLISECONDS) }
        }
    }

    // runs beside any batched write already scheduled, which then finds nothing left to write unless a later update came. A soon
    // write still queued picks up every update before it runs, so a burst of calls makes one write. The flag and the submit move
    // under one lock, so a call that finds a write queued knows it is already on the worker, ahead of what the caller queues next
    override fun writeSoon() {
        writes.runWhenOpen {
            synchronized(soonLock) {
                if (soonQueued.compareAndSet(false, true)) {
                    worker.submit(::writeQueued)
                }
            }
        }
    }

    override fun flush() {
        if (writes.isOpen) {
            write()
        }
    }

    private fun writeScheduled() {
        scheduled.set(false)
        write()
    }

    private fun writeQueued() {
        soonQueued.set(false)
        write()
    }

    private fun write() = synchronized(writeLock) {
        // a flush may have written this update already
        if (unwritten.getAndSet(false)) {
            val written = errorHandler.guardSdkCode(SdkErrorType.PersistedSdkStateWriteFail, false) {
                writeFile(fileSystem, path, synchronized(lock) { snapshot().toProto(base) })
                true
            }
            if (!written) {
                unwritten.set(true)
            }
        }
    }

    companion object {

        const val WRITE_DELAY_MS: Long = 1000L

        fun create(fileSystem: FileSystem, path: Path, state: PersistedSdkState) {
            writeFile(fileSystem, path, state.toProto(PersistedSdkStateProto()))
        }

        private fun writeFile(fileSystem: FileSystem, path: Path, proto: PersistedSdkStateProto) {
            fileSystem.writeAtomically(path, sync = false) { PersistedSdkStateCodec.encode(proto, it) }
        }
    }
}
