# UI prototypes

- Seven clickable HTML prototypes of the whole app (v0 baseline, v1–v6 redesigns). v3 was chosen; the rules carried
  into the app live in `docs/architecture/ui-v3-design.md`.
- The data under shared/library/ is the owner's real library. It is git-ignored: build it with
  `design/prototypes/tools/build_data.py` from pulled app data, and never commit or share it.
- shared/library/data.js is a 1 MB single line. Never open, cat or grep it; grep this folder only with
  `--exclude-dir=library`. Read `design/prototypes/shared/DATA_SHAPE.md` and the API header of
  `design/prototypes/shared/kit.js` instead.
- Dark theme only. The owner dislikes light themes.
- Judge layouts at 412×915 (Fold cover screen) and 884×1000 (inner screen).
- The in-page version switcher keeps the URL hash. Every version must handle every route below; a version that merges
  screens maps the route to its closest view.
- Demo flows use story `rr_141704`: it has real chapter text and the saved TTS session.

| Route | Screen |
|---|---|
| `#/library` | Library |
| `#/add` | Add Story |
| `#/story/{id}` | Story Details |
| `#/story/{id}/select` | Select Chapters |
| `#/story/{id}/trends` | Trends |
| `#/story/{id}/ai` | AI Controls |
| `#/author/{id}` | Other novels by the author of story {id} |
| `#/reader/{id}/{chapterId}` | Reader |
| `#/player` | Now Playing |
| `#/narration` | Audio generation hub |
| `#/narration/{id}` | Chapter audio for a story |
| `#/queue` | Downloads |
| `#/settings` | Settings hub |
| `#/settings/{tts,ai,data,tabs,cleanup,notifications,downloads,update}` | Settings sub-screens |
