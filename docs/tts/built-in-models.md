# Built-in voice models

- Owner verdict from a by-ear test on a whole real chapter: Kokoro v1.0 is as good as or better than v0.19, and Phonon's Harper voice is liked. Ming-3.0-tts 0.5B was rejected.
- Voice quality comes first. Do not swap a model for a faster or smaller one without the owner's listening test.
- Larger models (Fish S2 Pro, Voxtral, Breeze, 3-5B class) are out because they do not fit the 16 GB Bazzite that generates chapters.
- Kokoro v1.0 runs through sherpa-onnx with its US lexicon in front of espeak-ng, not the official PyTorch + misaki pipeline. That pipeline cannot run on a phone and needs 1.6-2 GB per copy on a computer. A speech-recognition check found both equally clear.
- The owner listens at 1.8x. Judge generation speed against that, on a warm phone, not against 1x.
- Licences: Phonon 31M weights and voices Apache-2.0; ptts MIT OR Apache-2.0; Kokoro Apache-2.0.
