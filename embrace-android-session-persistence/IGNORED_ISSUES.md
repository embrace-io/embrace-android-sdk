# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## A thread blockage over 2 MiB is dropped whole in multi-file mode

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/session/persistence/SessionPartLimits.kt`,
  `MAX_RECORD_BYTES`, applied by `spanRecords` in `SpanRecords.kt`
- **Why ignored:** The limit bounds memory and the size of a session part file. With default config a blockage only
  passes it if it has 80 stacktraces that each differ from the one before and average more than 24,000 characters. The
  drop is tracked as `SdkErrorType.CompletedSpansWriteFail`, or `SpanSnapshotsWriteFail` while the blockage is in
  progress. The message gives the span's type, size and limit, unless the same writer had already dropped another span of
  the session part.
- **Reopen if:** more or deeper stacktraces are captured by default, or that error becomes common.
