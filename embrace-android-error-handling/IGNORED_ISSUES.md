# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## Draining into a new sink waits on its records before closing the old one

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/logging/ErrorHandlerImpl.kt`,
  `ErrorHandlerImpl.drain`
- **Why ignored:** Unreachable: the SDK drains once, at start, and nothing replaces a sink a second time. If it did, the
  drain would wait out its timeout and log a spurious warning, losing no record.
- **Reopen if:** anything drains into a sink after start.
