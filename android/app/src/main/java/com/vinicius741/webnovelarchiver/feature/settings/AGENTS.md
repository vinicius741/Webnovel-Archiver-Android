# Settings

- Only a field named `buildKey` in a page's state rebuilds the page; patch everything else in place. Read typed drafts (sample text, tab name, API key) from the model at build time instead of emitting them, so typing never rebuilds.
- Pages that save as they change use `Autosave`. A choice that must save at once (engine, voice, model removal) updates the draft and flushes, so an older pending change is never saved over it.
- Run a write that must finish after its page closes under `NonCancellable` or in the process scope.
- Work that outlives its page (the full-backup export) belongs to an activity-level owner like `BackupExports`, not the page model. Its outcome dialog shows on whatever screen is open.
- Dialogs that must survive a fold (the debug speed test) follow model state, not renderer state.
- Only `SettingsHubCache` and `UnsavedSettings` are process-wide; all other settings state resets with its route.
