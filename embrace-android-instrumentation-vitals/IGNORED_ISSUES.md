# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## `SmoothnessCapture.close` frees an open moment's stamps while the vitals thread may still run

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/vitals/smoothness/SmoothnessCapture.kt`,
  `SmoothnessCapture.close`
- **Why ignored:** The race exists only while capture is disabled: every handler is already removed, and the collector
  and its buffers are dropped right after, so nothing is left to corrupt.
- **Reopen if:** anything but the teardown that follows `close` reads the collector's buffers, or capture can restart
  without a new collector.
