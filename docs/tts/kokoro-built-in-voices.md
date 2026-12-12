# Built-in Kokoro voices

- The owner rated Kokoro clearly above Google's voices and sherpa-onnx's Kitten.
- Kokoro runs inside the app, not as sherpa-onnx's separate Android TTS app. That app exposes one global speaker, so the voice could not be part of settings or the audio cache key. Also, only one sherpa-onnx engine app can be installed at a time.
- Models live under `tts_models` in the app's files dir, outside the library storage root, so full backups never carry them. Keep them there.
- sherpa-onnx's Android build statically links espeak-ng (GPL-3.0). That is fine for a personal app with public source. Revisit it if the app is ever distributed under terms that conflict with GPL-3.0. sherpa-onnx and the Kokoro model are Apache-2.0.
