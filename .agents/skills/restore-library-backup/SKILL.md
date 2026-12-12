---
name: restore-library-backup
description: Replaces the debug app's ENTIRE library on the webnovel_api36 emulator from a backup — no SAF picker, no app UI, all via `adb run-as`. Handles BOTH formats: `webnovel_backup_*.json` (metadata-only; host-side conversion + seed) and `webnovel_full_backup_*.zip` (complete: chapters, settings, metrics; restored through the app's own production pipeline via the debug-only `dev_restore_full_backup` launch extra). Use whenever the user mentions replacing/restoring/importing a backup onto the emulator or simulator, swapping the test novels for their real library, seeding the debug app from a backup file, or handing over any `webnovel_backup_*.json` / `webnovel_full_backup_*.zip` to install. Trigger phrases include "replace the app backup", "import this backup into the simulator", "load my library onto the emulator", "install the full backup", "swap the test novels for my real ones". This is the REPLACE path; it does NOT cover ANY physical-phone use.
---

## Before you start

- Never on a physical phone. `run-as` needs the debug variant on an `emulator-*` serial.
- The user wants a merge (keep current novels, add backup ones)? The app has no user-facing merge import. Say so; do not script one.
- Both workflows replace the whole emulator library. A JSON seed also resets settings to defaults; a ZIP overwrites them with the backup's. If the current library might matter, make a full backup first (Settings → Data & backup → Create) or ask.
- Workflow A is the only way to load a `webnovel_backup_*.json`: the app no longer offers JSON import to users.

```bash
SERIAL=emulator-5554   # from `adb devices -l`
PKG=com.vinicius741.webnovelarchiver.nativeapp.debug
ACT=com.vinicius741.webnovelarchiver.app.MainActivity
```

## Workflow A — `webnovel_backup_*.json`

1. Convert on the host. A raw backup copied onto disk is quarantined as corrupt, so this step is required. Save the summary: its `storyIdsSha256` is checked later.

```bash
VERSION=$(adb -s $SERIAL shell dumpsys package $PKG | grep -m1 versionName | tr -d ' \r' | cut -d= -f2)
rm -rf /tmp/webnovel_seed_staging
python3 scripts/backup_to_storage.py <backup.json> /tmp/webnovel_seed_staging --app-version "$VERSION"
```

2. Stage, wipe, extract.

```bash
tar --format ustar -C /tmp/webnovel_seed_staging -cf /tmp/webnovel_seed.tar .
adb -s $SERIAL push /tmp/webnovel_seed.tar /data/local/tmp/webnovel_seed.tar
adb -s $SERIAL shell chmod 644 /data/local/tmp/webnovel_seed.tar
adb -s $SERIAL shell am force-stop $PKG
adb -s $SERIAL shell "run-as $PKG sh -c 'rm -rf files/webnovel_archiver'"
adb -s $SERIAL shell "run-as $PKG sh -c 'mkdir -p files/webnovel_archiver && cd files/webnovel_archiver && tar xf /data/local/tmp/webnovel_seed.tar'"
adb -s $SERIAL shell "rm -f /data/local/tmp/webnovel_seed.tar"
```

- Keep the quoting: the remote command must reach adb as ONE argument (double quotes outside, `sh -c` payload in single quotes). Unquoted, `rm` fails with "Needs 1 argument", nothing runs, and the old data still looks like a success.
- `force-stop` before the wipe, or the live process can write state back over the seed.
- `ustar` because the device's toybox tar reads it reliably.

3. Check on disk before launching. `ls files/webnovel_archiver/stories/ | wc -l` and the `payload` lengths of `library_index.json` and `tabs.json` must match the converter summary. On a mismatch, re-extract; do not launch on a partial tree.

4. Launch with the report hook and poll. Delete the old report first: a stale one reads as success.

```bash
adb -s $SERIAL shell "run-as $PKG sh -c 'rm -f cache/dev_library_report.json'"
adb -s $SERIAL shell am force-stop $PKG
adb -s $SERIAL shell am start -n "$PKG/$ACT" --es dev_start_screen library --es dev_library_report 1
for i in $(seq 1 15); do
  sleep 2
  adb -s $SERIAL shell "run-as $PKG cat cache/dev_library_report.json" > /tmp/dev_report.json 2>/dev/null \
    && python3 -c "import json; json.load(open('/tmp/dev_report.json'))" 2>/dev/null && break
done
cat /tmp/dev_report.json
```

All must hold:

| Report field | Expected |
|---|---|
| `librarySize` | converter story count |
| `storyIdsSha256` | converter `storyIdsSha256` (proves the same stories in the same order, which a count cannot) |
| `totalChapterEntries` | converter chapter total |
| `downloadedChapterEntries` | `0` |
| `storageIssues` | `[]`; any entry means a seeded file was quarantined |
| `tabs[].storyCount` | sums to `librarySize` |

On any mismatch, investigate and re-seed; do not paper over it. To also prove the UI rendered it, follow the settle rules in `dev-launch-screen`.

## Workflow B — `webnovel_full_backup_*.zip`

The app restores the ZIP through its production restore pipeline (same as the Settings picker), then writes the report itself. A failed restore rolls back and leaves the live library untouched. The staged ZIP is deleted after the attempt.

```bash
python3 scripts/full_backup_expectations.py <zip>   # expected values
adb -s $SERIAL push <zip> /data/local/tmp/dev_restore_source.zip
adb -s $SERIAL shell chmod 644 /data/local/tmp/dev_restore_source.zip
adb -s $SERIAL shell am force-stop $PKG
adb -s $SERIAL shell "run-as $PKG sh -c 'cp /data/local/tmp/dev_restore_source.zip cache/dev_restore_source.zip'"
adb -s $SERIAL shell "rm -f /data/local/tmp/dev_restore_source.zip"
adb -s $SERIAL shell "run-as $PKG sh -c 'rm -f cache/dev_library_report.json'"
adb -s $SERIAL shell am start -n "$PKG/$ACT" --es dev_start_screen library --es dev_restore_full_backup dev_restore_source.zip
```

- The extra takes a path relative to the app's cache dir; absolute and `..` paths are rejected.
- It is slow: a 113 MB ZIP with about 10,800 chapters took 7-8 minutes. Poll as in A4 with `sleep 10` and 60 tries, then read the result with `adb -s $SERIAL logcat -d | grep "Dev full-backup restore" | tail -2`. It must say `Restored <librarySize> novels`.
- Verify with the A4 table, except `downloadedChapterEntries` must equal the script's `downloadedChapters` (not zero).
- Prove offline reading: `scripts/dev_library.sh open "<title substring>" --chapter 1` must show the chapter body, not `Preparing chapter`.

## Tell the user afterwards

- JSON seed: chapters show 0 / N and need re-downloading. Tabs, order, reading positions, scores and tags are kept. Theme, TTS, cleanup rules and the download queue are reset.
- Full ZIP: all of that plus downloaded chapters, settings and trend metrics. EPUBs are not in the backup and need regenerating.
