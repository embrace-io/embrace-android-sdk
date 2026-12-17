# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## The pre-start span buffer holds more calls than a session part's custom span budget

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/instance/BufferingSdkInstance.kt`,
  `MAX_BUFFERED_SPAN_CALLS`
- **Why ignored:** Buffering more leaves room to raise the span limit, or for calls that are rejected not to take a
  slot. Calls past the budget are dropped anyway, so the cost is a little wasted work in an app-controlled flow.
- **Reopen if:** buffered calls cost noticeable memory or startup time.
