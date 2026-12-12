# v3 · Restructured (chosen)

- The design the app now follows. Owner preferences from its feedback rounds live in
  `docs/architecture/ui-v3-design.md`.
- Five destinations (Library, Updates, Listen, Downloads, Settings) with a persistent mini player; story pages split
  into tabs (Overview, Chapters, Audio, Trends, AI).
- Routes that differ from the shared contract: `#/narration` → Listen; `#/narration/{id}` → Story › Audio tab;
  `#/story/{id}/trends` and `#/story/{id}/ai` → those story tabs; `#/story/{id}?tab=chapters`; `#/updates` (new);
  `#/player` opens the Now Playing sheet over the current screen (over Listen if opened directly).
- Updates is computed from the existing release forecast, so it needs no new backend.
- Prototype gaps: dragging in Up next only moves a novel to the top, and the "Removed from source" chapter chip is
  missing.
- QA hooks: `#/library?view=cover`, `?select=1`, `?sheet=filters`, `?q=…`; `#/reader/…?play=1`; `#/player?play=1`;
  `#/story/{id}/select?demo=1`; `#/narration?seg=gen|setup`; `#/updates?f=due|missing|soon|late|synced`.
