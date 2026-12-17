# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## Undelivered payloads written by 8.x are swept on a direct upgrade from 8.x

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/delivery/StoredTelemetryMetadata.kt`,
  `StoredTelemetryMetadata.fromFilename`, and `OrphanSweeper` in `embrace-android-storage`
- **Why ignored:** Parsing the 8.x file names was removed on purpose, and tests pin that such files are treated as
  orphans.
- **Reopen if:** direct upgrades from 8.x need to keep their undelivered data.
