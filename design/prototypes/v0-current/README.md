# v0 · Current app (baseline)

- A replica of the app before the v3 redesign, quirks included. Nothing is redesigned; use it to diff behavior and
  density against v1–v6.
- Unlike the shared data, v0 reads `story.bookmark` as a 1-based chapter number, so "From Bookmark" counts match
  the old app.
- QA hooks: `#/library?view=cover`, `?filters=1`, `?select=1`, `?tab=all`, `?idle=1` (nothing loaded, so the Continue
  listening card shows); `#/story/{id}?menu=1`; `#/reader/{id}/{ch}?play=1`; `#/player?play=1`;
  `#/narration/{id}?select=1`, `?ch={chapterId}` (chapter focus card); `#/story/{id}/ai?tab=description`.
