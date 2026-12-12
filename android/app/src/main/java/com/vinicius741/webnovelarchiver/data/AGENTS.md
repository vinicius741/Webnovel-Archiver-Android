# Persistence, backup and diagnostics

## Repository writes

- One storage lock: `transactionLock` is the `AppStorage` instance, also used by its `@Synchronized` methods and `MaintenanceCoordinator`. Add no second lock. Do no network I/O while holding it.
- Change an existing story with `updateStory(id) { latest -> ... }` or a `StoryMutations` patch. Never `addOrUpdateStory` a copy held across I/O: it reverts concurrent bookmark, download and sync writes.
- Change display preferences with `updateDisplayPreferences { latest -> ... }`, not read-copy-save. Two quick changes (tab + sort) otherwise overwrite each other.
- `library()`, `story(id)` and `queue()` return deep copies. Read-only callers use `readOnlyLibrary()`, `readOnlyStory(id)` or `LibraryReads.kt`, and never mutate what they get. Editors take the copy.
- The working library and queue load once and write through; never re-parse story/queue files. Inside `data/`, write them only through repository transactions or `*Locked` members under `transactionLock`.
- Restore, import and clear go through `replaceLibrary`, which bumps `libraryGeneration()`. Long-running work that commits into the library (fetch, sync, generation, compaction) captures it at start and rechecks it inside the commit `storageTransaction`. File writes go in that transaction, after the checks.
- Any new path that changes stored chapter content sets `epubStale = true` when an EPUB exists, persisted before the first chapter write (as cleanup does). A crash must never leave a "current" EPUB over changed chapters.
- A new settings file needs a `JsonDocument` (with normalize), a `Setting` handle with a defensive-copy get, and a line in `reloadJsonDocuments`. Without the last, it goes stale after restore or clear.

## Files and backups

- Durable JSON: readers must accept pretty files and any key order. Old files turn compact only on their next normal save; never mass-rewrite the library. A read I/O error is `IoFailure`, never `Corrupt`, so a good file is not quarantined. `SharedGson.pretty` is for user-facing exports only.
- The queue file stores finished jobs collapsed. Use `readQueueFile`/`writeQueueFile` only. Nothing may read a completed job's chapter fields; if something must, exclude that job from compaction.
- Restore works under `filesDir`, never `cacheDir`: Android may trim cache mid-restore, and a renamed tree keeps cache's group and setgid bit. The extraction is renamed into place, so its budget is all free space; do not add a copy of the tree.
- Restore must keep reading every manifest version ever written (`docs/architecture/full-backup-format.md`). If you change which chapters the exporter zips, change the version-2 derivation in `FullBackupManifestValidation` too.
- Backups are full ZIPs only. Do not re-add JSON export/import or "recover chapters from backup".
- Chapters a source stops listing stay in their story, flagged by `removedFromSourceAt` (`docs/sources/removed-from-source-chapters.md`). Never split them into a separate story copy and never drop downloaded text implicitly. Do not add a bulk delete for them: users read it as dismissing the notice, and it destroys the only copy.
