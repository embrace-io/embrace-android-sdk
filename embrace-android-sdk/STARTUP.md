# Starting the SDK

The SDK starts itself before `Application.onCreate()`, using [androidx.startup](https://developer.android.com/topic/libraries/app-startup).
Its manifest declares two initializers:

| Initializer | What it does | Remove it? |
|---|---|---|
| `ProcessLifecycleInitializer` | Observes activities, without starting the SDK | No: it keeps the process state right if you start the SDK late |
| `SdkStartInitializer` | Calls `Embrace.start(context)` | Yes, to start the SDK yourself |

Only the first start counts. Any later `Embrace.start()` is ignored, whichever of the methods below made it, and logs a warning if
it passed configuration.

## Starting it manually

Opt out of the automatic start if you configure the SDK when you start it (e.g. to add an OTel exporter), wait for user consent,
start it from an initializer of your own, or need it in a process other than the main one, as androidx.startup only runs there.

1. Remove `SdkStartInitializer` in your app's manifest:

   ```xml
   <manifest xmlns:tools="http://schemas.android.com/tools" ...>
       <application ...>
           <provider
               android:name="androidx.startup.InitializationProvider"
               android:authorities="${applicationId}.androidx-startup"
               android:exported="false"
               tools:node="merge">
               <meta-data
                   android:name="io.embrace.android.embracesdk.internal.startup.SdkStartInitializer"
                   tools:node="remove" />
           </provider>
       </application>
   </manifest>
   ```

2. Start the SDK in your `Application` subclass:

   ```kotlin
   class MyApplication : Application() {
       override fun onCreate() {
           super.onCreate()
           Embrace.start(this) {
               otel { addSpanExporter(exporter) }
           }
       }
   }
   ```

## Initialization order

Android runs content providers from the highest `android:initOrder` to the lowest, then `Application.onCreate()`.
`InitializationProvider` doesn't set one, so it runs after providers that do, such as Firebase's (100), and in no guaranteed order
relative to others that don't. Within androidx.startup, the only guarantee is that an initializer runs after its `dependencies()`.

`Application.onCreate()` is the only place where the app fully controls the order. Start the SDK there if any of these apply:

- **The app or another SDK calls `URL.setURLStreamHandlerFactory()`.** Android allows that once per process. The Embrace SDK wraps a
  factory that is already set, but if it starts first, the later call throws an `Error` that crashes the app unless caught.
- **Another SDK wraps networking, such as Akamai.** The Embrace SDK must start after it.
- **Another SDK handles uncaught exceptions.** Whichever is installed last runs first, and the others only run if it calls them.

## Bytecode initialization

`embrace { bytecodeInstrumentation { autoSdkInitializationEnabled.set(true) } }` makes the Gradle plugin insert `Embrace.start(this)`
at the top of `Application.onCreate()`. It is off by default, needs an `Application` subclass, and only has an effect if
`SdkStartInitializer` is removed. Don't combine it with manual configuration, as the inserted call runs first.

## Apps that disable androidx.startup

Removing `InitializationProvider` removes both initializers, so the SDK doesn't start by itself. Either set
`autoSdkInitializationEnabled` or start it manually.

The process state is still right in the following cases, in order of preference:

1. **The Gradle plugin is applied, and the app has an `Application` subclass.** `applicationInitTimingEnabled`, which is on by default,
   inserts a call at the top of `Application.onCreate()` that also observes activities. The SDK can then start at any time.
2. **The SDK starts in `Application.onCreate()`.** No activity exists yet, so none is missed.
3. **The SDK starts later.** It looks for activities whose windows are showing. This is best effort: before API 29 it only finds the
   activity passed to `Embrace.start()`, if any. When it finds none, the process counts as backgrounded until the next activity starts.

## Starting late, e.g. in Unity

Starting the SDK after an activity has been created logs a warning. Telemetry from before then, such as crashes and the app startup
trace, is missing. The process state is right as long as `ProcessLifecycleInitializer` is kept.

Unity runs C# only once its activity is showing, so `Embrace.Instance.StartSDK()` is always late. Either:

- keep the automatic start, which captures the whole launch. The later `StartSDK()` is ignored; or
- remove only `SdkStartInitializer`, in a custom manifest under `Assets/Plugins/Android`, if the app has to delay the start.

## Why not use androidx's ProcessLifecycleOwner?

`ProcessLifecycleMonitor` is a port of androidx's `ProcessLifecycleOwner`. In an app that leaves androidx.startup alone, both are
right, including when the SDK starts late.

Advantages of our own:

- **It works where androidx's initializer doesn't run:** in apps that disable androidx.startup, and in processes other than the main
  one. `ProcessLifecycleOwner` can't be attached any other way, so it silently reports the background forever, and the SDK would record
  no foreground sessions.
- **It can be told about activities that have already started.** androidx counts activities, so missing a start unbalances it.
- **It will let us drop `androidx.lifecycle`** once `AndroidxProcessLifecycleTracker` is deleted. This is a small gain:
  `lifecycle-process` is a 15 KB AAR that many apps already include. androidx.startup stays, as `profileinstaller` needs it.

Costs of our own:

- **We maintain it:** about 250 lines plus tests, against an 80 line adapter, and we have to port upstream fixes.
- **It is less proven.** androidx's has been widely used for years. Ours has only run in JVM tests and on an API 35 emulator.
- **It can briefly disagree with the app's own `ProcessLifecycleOwner`.** From API 29, androidx reports the foreground just after
  `Activity.onStart()` returns, and ours during it.
- **Most apps will run both,** so each activity callback is handled twice. The cost hasn't been measured.

We keep our own for now because the failure it avoids is silent and loses every foreground session. We don't know how many apps that
affects. If it is very few, androidx's is the better choice, with a warning when its lifecycle is still `INITIALIZED` once
`Application.onCreate()` runs. Before deleting the androidx tracker, measure how often that happens, and compare the two in production
with `pct_activity_process_lifecycle_tracker_enabled`.
