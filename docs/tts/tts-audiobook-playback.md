# Audiobook-style TTS playback

Chapters play only from generated packs (`PackTtsOutput`, see
[`narration-pregeneration-plan.md`](narration-pregeneration-plan.md)). The real-time render path
(`RenderedTtsOutput`, `LiveTtsOutput`) now serves only the Settings › Listening sample. Session and
lifecycle rules are in [`tts-podcast-player.md`](tts-podcast-player.md).

## Why the app plays its own stream

- `TextToSpeech.speak()` plays in the engine's process, so the app has no audio and no clock.
  Playing clips through one `AudioTrack` (`TtsPcmPlayer`) is what gives sample-exact pause, real
  elapsed/remaining time, scrubbing, timed skips and instant speed changes.
- Audio is made at 1x. Speed is `AudioTrack` time stretching at playback, so one pack works at
  every speed and a speed change is instant. Trade-off: fast speeds are stretched, not spoken
  faster by the voice, and may sound more processed.
- Pauses, phrase pauses and speed apply at playback, so changing them never needs new audio.
  Engine, voice and pitch are baked into the audio.

## Pacing

- Pauses are real time: `TtsPcmPlayer` writes more silence as speed rises, since stretching would
  shorten it. Time left divides by speed, so it reads a little short at fast speeds.
- The phrase pause goes in the middle of silent gaps already inside a sentence, so intonation is
  untouched. The gap threshold was measured on one Google voice only; other voices may differ.
- Word gaps cannot be set: voices run most words together with no silence to stretch.
- Pacing can only be judged by ear, which is why Settings has a Try it card (`TtsSamplePreview`)
  that plays through the same pipeline with unsaved values.

## Sentence splitting

- Fragments the sentence breaker splits wrongly (`"Stop!"` + `the guard shouted.`, `Dr.` + `Venn's`)
  are rejoined, or each piece gets its own closing intonation.
- Reader highlighting and narration share this code, so they stay aligned. Change them together.

## Positions

- A saved place is a sentence number, an offset and the sentence's opening text. Resolve by text
  first (`TtsPositionPlanning.resolve`): edits and cleanup shift numbers.
- A finished story keeps its place as `caughtUp`, so a chapter published later continues from it.
- The listening place is separate from the reading bookmark. Neither moves the other.
- Never fall back silently to another place. A place in a chapter that is not downloaded asks for
  the download; a caught-up story waits for its next chapter.
- A start that does not continue from the saved place first pushes that place into `history`
  (`TtsPositionPlanning.historyForStart`), even when nothing is playing, so a mistaken start is one
  tap to undo.
- Closing the Library "Continue listening" card hides it but forgets no place.

## Pause rules

- Opening the app restores a saved session paused and writes nothing, so its age stays accurate.
- A process-death restart plays only if the session was playing.
- A brief interruption (navigation prompt, assistant) auto-resumes. A phone call, ringing or
  answered, stays paused (`TtsInterruptionPlanning`).
- A sleep timer running out cancels pending auto-resume and releases audio focus. An end-of-chapter
  timer stops at the top of the next chapter, not by replaying the last sentence.
- Resume steps back further the longer the break (`TtsPositionPlanning.resumePoint`). It can be
  turned off in Settings › Listening.

## Platform notes

- In short-skip mode the skips are custom actions; Android shows them in the previous/next slots.
- The manifest's `TTS_SERVICE` `<queries>` entry is required, or Android hides other apps' engines
  from the Engine picker.
- Media3/ExoPlayer was rejected: see
  [`tts-media3-migration-evaluation.md`](tts-media3-migration-evaluation.md).
