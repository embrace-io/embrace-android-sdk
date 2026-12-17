# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## Draining into a new sink waits on its records before closing the old one

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/logging/ErrorHandlerImpl.kt`,
  `ErrorHandlerImpl.drain`
- **Why ignored:** Unreachable: the SDK drains once, at start, and nothing replaces a sink a second time. If it did, the
  drain would wait out its timeout and log a spurious warning, losing no record.
- **Reopen if:** anything drains into a sink after start.

## A `flush()` from inside a sink's `record()` turns off the recursion guard

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/logging/ErrorHandlerImpl.kt`,
  `ErrorHandlerImpl.useSink`
- **Why ignored:** Unreachable today: no sink calls `flush()` or `drain()` from `record()`, and the only production sink
  writes a private log.
- **Reopen if:** a sink calls `flush()` or `drain()` from `record()`, or another production sink is added.
