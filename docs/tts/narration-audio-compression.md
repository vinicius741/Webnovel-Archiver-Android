# Narration audio compression

- Owner rule: voice quality first. AAC-LC 64k is the smallest option the metrics could not tell from uncompressed audio, so it was chosen over Opus's further 2x saving.
- Kokoro's output has energy up to 12 kHz, including a vocoder hum near 10.8 kHz. Opus fed 24 kHz input cuts everything above about 11 kHz, which is nearly all of its measured loss. Full-band Opus (48 kHz input, Android 10+ encoder, plus resampling) is the next step, and only after a blind listening test by the owner.
- To compare codecs: encode each trimmed sentence separately, as packs store them. Rejoin them with the app's pauses and score against the uncompressed chapter with ViSQOL v3 (audio mode, 48 kHz, built from source), PESQ-WB and UTMOS.
- Do not use PEAQ (`peaqb`): it rated near-transparent files as annoying and a lossless file above the original. Do not score PESQ at 1.8x speed: stretching each copy separately breaks their alignment.
- Enabling the FDK encoder's afterburner is not worth it (4.716 against 4.719 ViSQOL).
- A new codec must keep the player's phrase pauses, which are detected from quiet gaps (`TtsPcmPlanning`). Check that they come out identical.
- JVM tests use a lossless fake codec. Only the connected `AacNarrationCodecDeviceTest` runs Android's real codecs, so run it on the emulator after codec changes.
