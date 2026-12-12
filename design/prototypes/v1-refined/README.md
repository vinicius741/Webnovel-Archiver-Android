# v1 · Refined

- The most conservative option: the same screens and navigation stack, rebuilt with a strict tonal system. The brown
  tonal color becomes a gold-tinted one, so every tonal button and selected chip is in the gold family.
- Library cards show one meta line (status, score with trend, "New chapter?", Patreon) and a coverage bar with a
  "Ch. N" bookmark label.
- Details leads with a filled "Continue reading · Ch. N" button plus Listen, then Sync / Get N / EPUB.
- Menus are bottom sheets; confirmations stay centred dialogs.
- Reader auto-scroll pauses for 3.5 s after you scroll by hand.
- QA hooks: `#/library?view=cover`, `#/reader/rr_141704/2800285?play=1`, `#/player?play=1`,
  `#/story/{id}/ai?tab=description`, `#/narration/{id}?chapter={cid}` (focus card), `#/story/{id}?focus=chapters`.
