# Pre-generated narration

## Owner decisions

- Generate at full speed in the background, with the screen off or another app in front. Heat and
  battery are the owner's call: no throttling, no charging requirement.
- Never delete generated audio automatically. Only the user deletes it. Packs of stories no longer in
  the library stay and are listed as detached audio.
- A chapter keeps the voice it was generated with. Later settings changes never touch queued jobs or
  existing packs; the voice changes only through Regenerate.
- Android TTS engines use the same generate-then-play flow as Kokoro.
- Generation has its own queue and screen, apart from Downloads.
- Playback never starts by itself when a chapter finishes generating. A pause is the listener's call.

## Why

- Generation runs in the app process. A separate process was rejected: `AppContainer` and the JSON
  stores are single-process by design.
- One clip file per sentence keeps sentence boundaries and durations exact. Do not cut sentences out
  of one chapter-long lossy stream: Android does not report encoder priming reliably (see
  `docs/tts/narration-audio-compression.md`).
- Deep Doze ignores wake locks, so screen-off generation needs the battery-optimization exemption.

## QA limits

- The emulator cannot show Doze. A forced deep idle does not stop generation even without the
  exemption, because the emulator CPU never suspends.
- Doze, One UI background limits and hours-long heat can only be judged on the owner's phone.
