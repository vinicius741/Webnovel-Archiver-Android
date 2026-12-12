# Prototype data shape

Fields come from `design/prototypes/tools/build_data.py`; read that, not the data file.

- `pub` is the source's publication status (ongoing, completed, hiatus, outdated, unknown). `status` is the app's own
  story status. They differ: a story can be `pub: ongoing` and `status: completed`.
- `bookmark` is a 0-based chapter index taken from the story's saved TTS position, or null.
- `patreon` is `{members, usd}` or null. `usd: 0` means the amount is unknown.
- Only featured stories (up to 24 with covers, plus the session story and stories with chapter text) carry real
  chapter lists. The kit makes up "Chapter N" lists for the rest.
- Real chapter text exists for only a few stories. Every other chapter reuses text from that pool, so text does not
  match the chapter title.
