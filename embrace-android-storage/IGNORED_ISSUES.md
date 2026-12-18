# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## `WriteBarrier.open` lets concurrent `runWhenOpen` calls overtake held writes

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/store/file/WriteBarrier.kt`, `WriteBarrier.open`
- **Why ignored:** The reordering changes nothing written: every held write only queues a task that serializes the
  store's current state on one worker with a pending flag, so the same bytes reach disk in any order.
- **Reopen if:** a held write does anything but queue that serialization.

## Undelivered payloads written by 8.x are swept on a direct upgrade from 8.x

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/storage/SdkDirEntries.kt`, `isPayloadEntry`, and
  `src/main/kotlin/io/embrace/android/embracesdk/internal/storage/OrphanSweeper.kt`, `OrphanSweeper.sweep`
- **Why ignored:** Parsing the 8.x file names was removed on purpose, and tests pin that such files are treated as
  orphans.
- **Reopen if:** direct upgrades from 8.x need to keep their undelivered data.

## Batched persisted SDK state from the last second before a native crash or kill is lost

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/store/file/FilePersistedSdkStateStore.kt`,
  `FilePersistedSdkStateStore.scheduleWrite` (`WRITE_DELAY_MS`)
- **Why ignored:** Batching coalesces updates made close together into one write. State that is re-derived or
  superseded, such as the user session's last activity, is left to the batch, and so are permanent session properties:
  a soon write is shared only while one is still queued, so properties set a few milliseconds apart would each cost a
  write, where the batch writes once for all set within its delay. State that identifies or attributes telemetry,
  and the user ID, is written at once with `writeSoon`. A JVM crash and SDK shutdown flush the batch; a native crash or
  a kill has no hook, so up to the batch delay of the batched state is lost, as part telemetry loses up to its own write
  delay.
- **Reopen if:** a batched field becomes one the next launch relies on to identify or attribute telemetry, or a lost
  permanent session property is seen to misattribute telemetry.
