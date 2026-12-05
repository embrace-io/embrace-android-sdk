# embrace-android-state

Holds what the SDK knows about state: named aspects of an app's runtime environment, such as the network or the
current screen, each having a single value at any moment.

Everything lives under `io.embrace.android.embracesdk.internal.state`.

- `model`: what a data source declares and reports. A data source emits a `StateDeclaration` once and a `StateUpdate`
  per change, both over the event bus.
- `recorder`: `StateRecorder` handles both. It puts the changes of all states into a single order, keeps each
  state's current value, applies each state's limit, and decides what a session part's journal lists.
- `snapshot`: the values of all states at a single moment. `StateSnapshots` is how logs and spans read the values, with no lock.
- `journal`: what the recorder hands a session part's journal. The file itself is written and read by
  `embrace-android-session-persistence`.
- `replay`: the events made of the journal's records for an app's own log receivers.

The module is plain JVM code with no Android dependency, so that every module that reports, reads or persists state
can depend on it.
