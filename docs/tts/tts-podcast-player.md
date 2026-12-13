# Podcast-style TTS player

Playback details (positions, pause rules, pacing) are in
[`tts-audiobook-playback.md`](tts-audiobook-playback.md).

## Session vs. story position

Two stores, kept separate on purpose:

- **Session** (`tts_session.json`): what is loaded now. Cleared by an explicit stop and by natural
  completion. Drives the notification, media session, Reader dock and mini-player.
- **Story positions** (`tts_positions.json`): each story's last place. Survive stop; completion keeps
  them as `caughtUp`. Only a content-variant switch clears one (`TtsEngine.stop` with
  `forgetPosition`), because sentence numbers differ between source and polished text.

## Lifecycle

- Playback lives in the process-wide `TtsEngine` and `TtsForegroundService`. Leaving the Reader or
  the app never stops it; only stop, completion or process death do.
- Permanent audio-focus loss pauses and keeps the session. It must not stop and wipe the place.
- A session ending stops the foreground service and removes the notification. No idle service with
  a dismissable notification.
- The manifest's `MediaButtonReceiver` and the service's `MEDIA_BUTTON` filter let a media button
  restart playback after process death.

## Write cadence

- Both files are fsync'd atomic writes under the shared storage lock, so progress writes are
  throttled (see `TtsSessionStore`). A switch to another story writes the old story's position first.
- While playing, the repository's session can lag the live place. Screens must show
  `TtsEngine.playbackState`, not the stored session.
- `history` is most of each file. Trimming it would change the backup format, so it stays.

## Player and Reader

- Now Playing's Read along opens the Reader with `AppNavigator.bringToTop`, so Back always returns
  to Now Playing.
- While its chapter is read aloud, the Reader replaces chapter navigation with `ReaderPlayerDock`,
  so stray taps cannot jump chapters.
- Read-along has one controller per Reader page (`ReaderReadAlong`), so no other screen can cancel
  it. The page script only renders what it is told, and it pulls the current state on load, on
  becoming visible and every second while visible. A mismatch makes the controller catch up and log
  `read_along_healed` (READER).
- Chapter auto-follow fires only on the current route and only for a page that was reading along
  (`ReadAlongState.showsPlayer`). Opening another chapter of the playing story, or a skip from the
  player, must not drag the user back to the playing chapter.

## Testing media buttons

- `adb -s "$EMULATOR_SERIAL" shell cmd media_session dispatch <key>` and `input keyevent 85` use the
  same media-session dispatch as Bluetooth. `dumpsys media_session` shows which session gets
  buttons.
