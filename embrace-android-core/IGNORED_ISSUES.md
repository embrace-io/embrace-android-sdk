# Ignored issues

Known issues in this module that are deliberately left unfixed, as the Ignored Issues section of the
repository's `AGENTS.md` describes.

## Log attributes that are neither `Parcelable` nor `Serializable` become "not serializable"

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/logs/LogServiceImpl.kt`,
  `LogServiceImpl.checkIfSerializable`
- **Why ignored:** A value that cannot be serialized cannot be written as its proper value.
- **Reopen if:** the logging API documents that it accepts such values.

## Turning multi-file persistence off remotely deletes the previous launch's undelivered session parts

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/resurrection/SessionPartReader.kt`,
  `SessionPartReader.readPersistedSessionParts`
- **Why ignored:** Reading the parts would mean handling two payload formats, an overhead not worth it for a rare,
  one-time switch whose loss is not expected to be material.
- **Reopen if:** multi-file persistence is switched off often, or for many apps at once.

## Old preference values can stay after a failed upgrade

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/prefs/SharedPrefsMigrator.kt`,
  `SharedPrefsMigrator.migrate`
- **Why ignored:** The old values stay in the app's default `SharedPreferences` when the process dies before their
  removal is written, or when the migration cannot load them. Only the app can read them, and they are a small amount of
  unused data.
- **Reopen if:** the SDK reads the old values again, or they stay after a migration that loaded them in a process that
  lived.

## `SessionPartReader.deliver` does not catch `ExecutionException` from intake

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/resurrection/SessionPartReader.kt`,
  `SessionPartReader.deliver`
- **Why ignored:** Intake's task does not fail this way in production.
- **Reopen if:** intake's task can throw, so a failing part would stay on disk without counting retries.

## A user session's last activity updated in the last second before a native crash or kill is lost

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/session/orchestrator/SessionOrchestratorImpl.kt`,
  `scheduleLastActivityUpdate`, and `transitionUserSession` when going to the background starts no new part; the
  persisted SDK state's batch is in `embrace-android-storage`
- **Why ignored:** Last activity is updated every 20 or 60 seconds in the foreground, and on going to the background
  when background capture is off. It is left to the persisted state's batch, so after a native crash or a kill the
  next launch can read an activity time up to one interval older. The `embrace-android-storage` entry on batched state
  gives the rule.
- **Reopen if:** the next launch's continue-or-end decision for a user session is found wrong because of it.

## A permanent session property set or removed in the last second before a native crash or kill is lost

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/capture/session/EmbraceUserSessionProperties.kt`,
  `persistPermanentProperties`; the persisted SDK state's batch is in `embrace-android-storage`
- **Why ignored:** Permanent session properties are left to the persisted state's batch rather than written soon, since
  an app can set many of them a few milliseconds apart and each soon write would then be a write of its own. After a
  native crash or a kill, the next launch can miss a property set within the batch delay before it; apps that set their
  properties on every launch set it again. The `embrace-android-storage` entry on batched state gives the rule.
- **Reopen if:** a lost permanent session property is seen to misattribute telemetry.

## In single-file persistence mode, a soon write is not ordered ahead of a new part's first snapshot

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/session/orchestrator/SessionOrchestratorImpl.kt`,
  `transitionState`
- **Why ignored:** The persisted state's soon write and the multi-file mode's part files share the persistence worker,
  so the state is on disk before the part's files. The single-file mode's first snapshot is cached on another worker,
  so a death in the instant between the two can leave the next launch restoring the previous user session or part
  index, so that it continues an ended session or reuses the new part's index, or delivering the new part under the
  previous classification. Ordering them would mean moving the single-file cache onto the persistence worker.
- **Reopen if:** a reused part index, a stale classification or a continued ended user session is seen from
  single-file mode.

## In single-file persistence mode, a resource change reaches the cached session only at a later periodic cache

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/session/orchestrator/SessionOrchestratorImpl.kt`,
  the periodic caching started in `transitionState`
- **Why ignored:** The single-file mode caches the whole session on a fixed cadence by design, so a hosted SDK version
  or build id set just after a cache can be missing from a session resurrected after a native crash or kill. A
  background part is cached on a tick only after another update marks its state changed
  (`PayloadCachingServiceImpl.startCaching`), so there it can wait longer. The single-file mode is deprecated, and
  the multi-file mode, the default, writes a part's metadata at once when the build's identity changes.
- **Reopen if:** the single-file mode becomes the default again, or a missing hosted SDK version or build id is seen
  from it.

## The empty crash envelope cached on going to the background keeps the resource of that moment

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/session/orchestrator/SessionOrchestratorImpl.kt`,
  `transitionState` (`cacheEmptyCrashEnvelope`) when going to the background starts no new part
- **Why ignored:** The envelope is what a sessionless native crash is sent with, and it is cached once per transition
  to the background by design. A hosted SDK version or build id set after it is missing from such a crash until the app
  next goes to the foreground, which starts a part written with the current resource, and back, which caches a new
  envelope.
- **Reopen if:** hosted SDKs set their version or build id later than the first transition to the background, or a
  sessionless native crash is seen without them.

## A span that ends while the first session part starts, after a background start with capture off, gets no link to it

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/session/orchestrator/SessionOrchestratorImpl.kt`,
  `SessionOrchestratorImpl.transitionState`, and `BackgroundStartupSessionPartSpan.onSessionPartStarted`
- **Why ignored:** Span links stay paused from a background start with background capture off until the first session
  part's start attributes are set, so no link is made before the part exists or without its user session id. A span
  started and ended on another thread between the part becoming active and that point (the part's listeners, the user
  session's write and, on Android 11 and later, a call to the activity manager) carries the part's ids but no `EndedIn`
  or `EndSessionPart` link. It can happen once per process, and resuming earlier would make links without the user
  session id.
- **Reopen if:** the transition does slow work before the part's start attributes are set, or a span's link becomes
  the only way to attribute it to its session part.
