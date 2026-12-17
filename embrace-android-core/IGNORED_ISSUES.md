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
