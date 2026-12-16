# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## `unity_build_id` and `javascript_patch_number` share one persisted slot

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/store/HostedBuildId.kt`, `HostedBuildId`
- **Why ignored:** A Unity build cannot set what only a React Native hosted SDK sets, and the reverse, so the two never
  compete for the slot.
- **Reopen if:** one hosted SDK can report both values.
