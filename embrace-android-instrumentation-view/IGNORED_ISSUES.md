# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## Manual views left open block a manual `startView` of any new name once the limit is reached

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/instrumentation/view/ViewDataSource.kt`,
  `ViewDataSource.startView`, capped by `breadcrumb.fragmentLimit` (100 by default)
- **Why ignored:** The cap works as designed: once the maximum number of manual views is open, no more are opened.
  Reaching it takes a coding mistake in the app, such as not ending manual views or keeping more open than the limit.
- **Reopen if:** the SDK starts manual views on the app's behalf, or counts views the app cannot end, so an app can
  reach the cap without a mistake of its own.
