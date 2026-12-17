# Starting the SDK

The SDK starts itself before `Application.onCreate()`, from a `ContentProvider` with the highest `android:initOrder`, so it runs before
other libraries' providers unless they use the same value. androidx.startup can't do that, as it runs initializers in no defined order.

| Provider | Purpose |
|---|---|
| `ProcessLifecycleProvider` | Observes activities, so that the process state is right however late the SDK starts. Keep it |
| `SdkStartProvider` | Calls `Embrace.start(context)`, if the app has an app ID. Remove it to start the SDK yourself |

Only the first start counts. Later ones are ignored, and log a warning if they supply configuration.

## What is captured

| Stage of the process | Captured? |
|---|---|
| Process creation, `attachBaseContext()` | Only as time: the cold startup trace begins when the process was requested (created, before API 33) |
| Other content providers, `Application.onCreate()` | Yes. Starting in `Application.onCreate()` misses whatever runs before the call |
| First activity, first frame, foreground and background | Yes. The first session begins when the SDK starts, not at the first activity |
| Process started in the background, e.g. by a push | Crashes and logs. Sessions only if background activity capture is enabled |
| Processes other than the main one | No, unless the app starts the SDK in their `Application.onCreate()` |

Until the first activity starts, the process counts as backgrounded. With background activity capture off, which is the default, a crash
before then is sent without a session.

## Opting out

Add this to the app's manifest, then call `Embrace.start(this)` in `Application.onCreate()`. A library's manifest only works if it is
merged before the SDK's.

```xml
<provider
    android:name="io.embrace.android.embracesdk.internal.startup.SdkStartProvider"
    android:authorities="${applicationId}.embrace-sdk-start"
    tools:node="remove" />
```

Opt out if the app:

- adds OTel exporters or supplies other configuration, which is dropped once the SDK has started
- waits for user consent
- calls `URL.setURLStreamHandlerFactory()`, which throws an `Error` if the SDK has already set one
- uses another SDK that wraps networking, such as Akamai, as the SDK must start after it

`autoSdkInitializationEnabled` in the Gradle plugin inserts the call for you, without configuration. Starting after an activity has been
created logs a warning, as earlier telemetry is missing.

## Hosted SDKs

React Native, Flutter and Unity can attach to the running SDK: check `Embrace.isStarted`, start it if the app opted out, then send their
versions and install their own error handlers. Until they attach:

- their errors aren't captured, and payloads have no hosted versions, or after an app update, the previous build's
- exporters configured from JavaScript or Dart are too late, so those apps must opt out

## Why not use androidx's ProcessLifecycleOwner?

Both are right in a default setup. androidx's silently reports the background forever if an app disables androidx.startup, and in processes
other than the main one, so no foreground sessions are recorded. Ours will also let us drop `androidx.lifecycle`, though many apps include
that anyway.

In return, we maintain about 130 lines that have had no production use, most apps run both trackers, and ours reports the foreground
slightly earlier from API 29. If few apps disable androidx.startup, androidx's is the better choice. Measure that, and compare the two with
`pct_activity_process_lifecycle_tracker_enabled`, before deleting the androidx tracker.
