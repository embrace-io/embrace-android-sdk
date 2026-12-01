# embrace-android-state

The recorder for runtime state (network, power saving, the current screen and any other state a data source
declares) when the second version of state capture is switched on.

- `StateRecorder` numbers every change of every state in one sequence, holds the current values as an immutable
  `StateSnapshot`, keeps a short `StateWindow` of recent snapshots for placing a time, and applies the per-state and
  global change limits.
- `journal/` holds the per-session-part journal: its binary format, the single-worker writer and the reader, and
  `ChangeLogBuilder`, which turns a journal into the `emb-states` span delivered with the part.

Nothing in this module reads or writes a file on the thread that reports a change.
