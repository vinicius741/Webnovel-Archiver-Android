# Adding a Novel Source

- A conventional HTML source is one `SourceProvider`, sanitized fixtures and tests, and one entry in
  the explicit `SourceRegistry` list.
- Do not add source-name or host switches to sync, downloads, Settings or UI code. Declare the
  behavior on the provider's `SourceDescriptor` instead.
- The descriptor `id` is a permanent storage key. Never rename it after release. `displayName` may
  change.
- `hosts` must list every story and chapter host. Only `www.` is stripped; list `m.` and other
  subdomains.
- Story and chapter IDs must be stable. Reject malformed URLs; never fall back to timestamps or random
  IDs. Never change the ID algorithm of a source that has shipped: story IDs, chapter IDs, chapter
  file paths and backups depend on it.
- `getChapterList` must throw `SourceChapterListIncompleteException`, never return a partial list,
  when a TOC page is blocked or a page cap is hit before the end is seen. Full sync treats missing
  chapters as removed.
- Set `NovelMetadata.score` only from a quality score the source publishes; never make one up. A score
  takes one of the four Details stat cells. Suitability ratings (FFN K/T/M, AO3) go in
  `sourceMetadata.contentRating`.
- A source whose Cloudflare rules challenge OkHttp on every session sets
  `networkPolicy.browserTransportOnly` and `userAgentMode = SourceUserAgentMode.WEBVIEW` (see
  `docs/cloudflare/source-reliability-implementation.md`).
- For JSON/GraphQL APIs, login or JavaScript-driven sources, override `loadStory` as one unit instead
  of bending the HTML parsing hooks.
- Provider tests cover metadata, chapter order and stable IDs, content cleanup, URL variants and
  malformed pages.
- When the source renders pages in the browser or needs browser verification, import a story and
  download a chapter on the emulator.
