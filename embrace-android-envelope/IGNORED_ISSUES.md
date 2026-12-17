# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## `addChangeListener` can hide a concurrent change from existing listeners

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/envelope/resource/EnvelopeResourceSourceImpl.kt`,
  `addChangeListener`
- **Why ignored:** There is one listener, added once when the first session part starts, so no existing listener can
  miss a change while another is added.
- **Reopen if:** a second listener is added.
