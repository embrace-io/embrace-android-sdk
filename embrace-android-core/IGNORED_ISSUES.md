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

## One throwing connectivity listener stops the rest from hearing a status change

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/capture/connectivity/EmbraceNetworkConnectivityService.kt`,
  `EmbraceNetworkConnectivityService.notifyNetworkConnectivityListeners`
- **Why ignored:** No listener the SDK registers can throw today, and the outer guard keeps a throw from reaching the
  app, so guarding each listener would harden against nothing observable.
- **Reopen if:** a listener that can throw is registered, including one from outside the SDK.

## An ended session part's final metadata takes the resource as of its write, not as of the part's end

- **Where:** `src/main/kotlin/io/embrace/android/embracesdk/internal/session/orchestrator/SessionPartWriterImpl.kt`,
  `SessionPartWriterImpl.flushFinalWrites`, which calls `SessionMetadataWriter.write` in
  embrace-android-session-persistence
- **Why ignored:** The envelope metadata is read when the part ends, but the resource is read when the worker writes,
  and what the worker writes is the source of truth for the persisted part's resource. A resource change can always
  arrive while parts are switching, and whether it counts for the ended part depends on whether it reaches the worker
  before that part's final write.
- **Reopen if:** the resource gains a value the SDK sets for each session part, so a late change would put the next
  part's value in the ended part. Values that can change at any point in a process, such as the React Native bundle id,
  are covered by this entry.
