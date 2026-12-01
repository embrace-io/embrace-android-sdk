# embrace-android-state

The recorder for runtime state (connectivity, battery saver, the visible screen, and anything else a data source
declares) when the second version of state capture is switched on.

- `StateRecorder` numbers every change of every state in one sequence, holds the current values as an immutable
  `StateSnapshot`, keeps a short `StateWindow` of recent snapshots for placing a time, and applies the per-state and
  global change limits.
- `journal/` holds the per-session-part journal: its binary format, the single-worker writer and the reader, and
  `ChangeLogBuilder`, which turns a journal into the `emb-states` span delivered with the part.

File access here only ever happens on a background worker, never on a reporting thread.
