# v2 · Modernized

- Same information architecture as today, rebuilt as Material 3 Expressive: tonal surfaces, large shapes, bottom
  sheets for every menu and confirmation.
- Story-scoped screens take their color from the story's cover (sampled in `design/prototypes/v2-modern/js/core.js`).
- Details has split buttons for Download remaining and EPUB; tag chips filter the library.
- Reader bars hide on scroll; a "Back to the voice" chip appears after you scroll away from the spoken sentence.
- Icons load as a Material Symbols subset: add any new icon name to the `icon_names` list in
  `design/prototypes/v2-modern/index.html`, keeping it alphabetical.
- QA hooks: `#/library?view=cover`, `?select=1`, `?tag=LitRPG`, `#/reader/{id}/{ch}?play=1`, `#/player?play=1`,
  `#/narration/{id}?chapter={ch}`, `#/story/{id}/ai?tab=desc`.
