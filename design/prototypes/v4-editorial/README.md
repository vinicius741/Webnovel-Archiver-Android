# v4 · Editorial

- The app as a private library and literary quarterly: serif type, ink-dark pages, one copper accent, hairline rules
  instead of shadows.
- Navigation is a running foot (Library · Listen · Downloads · Settings) plus a Contents sheet (book icon, top left)
  that lists every section and settings page.
- Library has Shelf view (covers on planks) and Index view (catalog rows, with letters when sorted by Title).
- Story subjects filter the library on tap; at ≥820 px the story page becomes a two-page spread.
- Now Playing puts the current passage, not the cover, at the center.
- QA hooks: `?view=index|shelf`, `?tab=all|<name>`, `?select=1`, `?sheet=sort`, `?filters=1`, `?contents=1`,
  `?listen=1` (any route: start the saved session), `?menu=1` / `?toc=1` (story), `?play=1&shot=1` (reader; shifts
  instead of scrolling so headless shots capture the highlight), `?play=1` / `?sheet=sleep` (player), `?demo=1`
  (select), `?group=patreon`.
