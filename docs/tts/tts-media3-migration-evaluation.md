# TTS and Media3

## Decision

- Keep `MediaSessionCompat` and play through one `AudioTrack`. Do not use Media3 or ExoPlayer.
- Why: a chapter is one growing stream with its own pauses, which fits one `AudioTrack`. A playlist
  of hundreds of sentence clips would also show each sentence as a track on system surfaces. The
  current session already handles lock screen, notification, Bluetooth, headset buttons and restarts.
- Revisit when Android Auto or Automotive is wanted. Migrate in a change of its own, never mixed
  with other playback fixes.

## Scope of a future migration

- Replace `MediaSessionCompat` and `androidx.media:media` with the Media3 session stack.
- Keep the current service actions working during the switch, so existing notification and
  media-button intents still reach the service.
- On the emulator, re-test start, pause, resume, skips, stop, lock-screen controls, media-button
  events, background playback, process-death restart and resuming a saved session.
