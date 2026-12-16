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
