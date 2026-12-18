# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## An ended session part's final metadata takes the resource as of its write, not as of the part's end

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/session/persistence/SessionMetadataWriter.kt`,
  `SessionMetadataWriter.write`, called from `SessionPartWriterImpl.flushFinalWrites` in embrace-android-core
- **Why ignored:** The envelope metadata is read when the part ends, but the resource is read when the worker writes,
  and what the worker writes is the source of truth for the persisted part's resource. A resource change can always
  arrive while parts are switching, and whether it counts for the ended part depends on whether it reaches the worker
  before that part's final write.
- **Reopen if:** the resource gains a value the SDK sets for each session part, so a late change would put the next
  part's value in the ended part. Values that can change at any point in a process, such as the React Native bundle id,
  are covered by this entry.
