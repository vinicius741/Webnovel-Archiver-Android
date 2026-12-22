# Generated narration

Also covers `feature/narration/`, `feature/details/ChapterAudio.kt` and `scripts/narration-server`. Design: `docs/tts/narration-pregeneration-plan.md`, `docs/tts/remote-narration-servers.md`, `docs/tts/narration-audio-compression.md`.

## Rules

- Chapters play only from a complete pack that matches the chapter's text fingerprint (`NarrationCoordinator.readyPack`). Do not add a real-time speech path for chapters. Without a pack, queue the chapter and wait.
- Audio made from older text still plays: playback prepares the pack's own `recipe.sentences`, not the current text. Keep that when changing text preparation.
- Never swap in another engine or voice, for generation or for the Listening settings sample. A built-in model that is not on the phone generates on the owner's computers instead.
- Reused clips are copied, never re-encoded.
- Keep-ahead only adds jobs. It never removes ones the user queued.
- A computer that cannot be reached or is busy pauses or waits. It never fails jobs.
- Every listen entry point goes through `ListenStarts.playIfGenerated`. The story page's Listen button resumes the story's listening place, never the bookmark's chapter (unless the story has no place).
- A start away from the saved place records that place in history first (`TtsPositionPlanning.historyForStart`).
- New audio deletes wait behind the Undo bar (`ui/UndoBar.kt`) before removing anything.
- Battery: progress notifications, here and in `download/`, go through `NotificationThrottle`. Put what the user must see at once in its urgent key.
- Listen screen: only a `ListenBuildKey` change rebuilds it. Progress ticks patch views in place. Keep live-only fields out of the key.

## Narration server

- Rust, runs on both owner computers: Bazzite (systemd user unit) and the MacBook (launchd agent). A change must keep both working.
- No CI runs it. Test with `cargo test` in `scripts/narration-server`; the build needs `SHERPA_ONNX_LIB_DIR`, which `setup.sh` sets.
- `setup.sh` builds sherpa-onnx from pinned source with the Kokoro token fix in `build-sherpa.sh`. Keep the guard after phonemization on both paths. After a change, run `NARRATION_DATA="$DATA" SHERPA_ONNX_LIB_DIR="$DATA/lib" cargo test kokoro_over_limit -- --ignored` with the installed server data folder as `DATA`.
- `/v1/status` is polled every 30 s. It must not load a model or keep the computer awake.
