# Text-to-speech, the player and the Reader

Also covers `feature/player/` and `feature/reader/`. Generated chapter audio: `narration/AGENTS.md`.

- `TtsEngine` plays chapters only from generated packs (`PackTtsOutput`). Keep speech engines and models out of it.
- A pause is the listener's decision. Only an explicit play, or recovery from a brief interruption, may start audio. Moves, restores and restarts keep the pause.
- `TtsTextPreparation.CHUNKING_VERSION` is stamped on saved places and on every narration pack. Bumping it:
  - marks every generated pack stale, so no chapter plays until it is generated again;
  - sends anchorless places saved under an older version through `TtsTextPreparation.legacyChunkTexts`, which is the version-1 numbering. Before a bump, make `TtsPositionPlanning.resolve` remap each older version with its own numbering, or those places land on the wrong sentence.
  - Places with an anchor resolve by text and need nothing.
- `TtsSessionStore` throttles plain forward progress (`PROGRESS_INTERVAL_MS` is the most a process death loses). Pause, stop and finish must still write at once.
- Battery: `TtsPcmPlayer` sleeps until its next event instead of polling, sleeps until a command while paused, and the notification re-posts only when `TtsNotificationManager.contentKey` changes. The Reader scrolls only when the spoken sentence nears the screen edge, not on every sentence. Keep all of these.
- Kokoro v0.19 is retired, not removed: it is not offered and its settings move to v1.0, but its packs still play and the servers still run it.
- The Phonon native library (`libptts_ffi.so`) is rebuilt with `scripts/phonon/build-android-lib.sh`.
- When the computers generate, a built-in model needs no download on the phone. Live speech (`LiveTtsOutput`) then uses the phone's engine (`TtsEnginePlanning.standIn`); the Listening sample generates on the computers and never borrows that voice.
- Player and Reader UI collect state only while visible (`bindWhileAttached`, `launchWhileVisible` in `ui/StateBinding.kt`), so nothing renders in the background or with the screen off. New playback-driven UI must do the same.
