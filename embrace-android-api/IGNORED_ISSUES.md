# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## Libraries compiled against 9.x do not link against 10.x

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/api/DeprecatedAliases.kt`, the deprecated
  typealiases
- **Why ignored:** 10.0 is a major version. The typealiases keep source compatibility only, which is the accepted cost
  of the API rework.
- **Reopen if:** a minor or patch release breaks binary compatibility again.

## `NetworkRequestDsl.networkCaptureInfo` can only be set with the deprecated `NetworkCaptureData`

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/network/NetworkRequestDsl.kt`,
  `NetworkRequestDsl.networkCaptureInfo`;
  `src/main/kotlin/io/embrace/android/embracesdk/network/http/NetworkCaptureInfo.kt`, `NetworkCaptureInfo`
  (`@SubclassOptInRequired(InternalApi)`), and
  `src/main/kotlin/io/embrace/android/embracesdk/internal/network/http/NetworkCaptureData.kt`
- **Why ignored:** The DSL is new in 10.0, and it need not offer a non-deprecated way to build the capture info that the
  deprecated `NetworkCaptureData` builds.
- **Reopen if:** `NetworkCaptureData` is removed while the DSL still takes `NetworkCaptureInfo`.

## Deprecated aliases' `ReplaceWith` quick-fixes omit imports

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/api/DeprecatedAliases.kt`, the `ReplaceWith`
  arguments
- **Why ignored:** The IDE imports the replacement or suggests importing it.
- **Reopen if:** a quick-fix produces code that does not compile even after the IDE's import suggestion.
