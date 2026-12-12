# v5 · Home feed

- Opens on a Home feed that answers "what next, and what's new": Continue card, live download and generation strips,
  "Likely out now" (forecast due), a 7-day release radar, and Up next per tab. Library is search-first.
- Floating pill nav: Home · Library · Listen · Downloads. Settings and Add are round buttons on Home.
- Switching tabs replaces history, so Back from any tab lands on Home. Sheets and dialogs push a history entry, so
  Back closes them first.
- `#/` and `#/home` open Home; `#/narration` is the Listen tab.
- Story, Reader and Now Playing take their accent from the cover. Now Playing has a karaoke-style sentence fill and a
  tappable transcript mode.
- QA hooks: library `?view=cover|list`, `?select=1`, `?focus=1`, `?smart=due`, `?tab=<id>`; `?play=1` on home, reader
  and player; `?lyrics=1` on player; `?menu=1` on story; `?demo=1` on select.
