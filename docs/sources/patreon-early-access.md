# Patreon Early-Access Chapters

A story from any source can link one Patreon collection, or all of a creator's posts. Each sync stores
the paid chapters the user's own account can read and retires each copy once its public chapter has
downloaded.

## Invariants

- Patreon is a supplement to a source story, not a novel source. Do not give it a `SourceProvider`
  or a `SourceRegistry` entry.
- Sign-in goes through Firefox plus Cookie-Editor because Google refuses sign-in inside an embedded
  WebView, and a Custom Tab's cookies belong to the browser. Do not try to run Patreon login in the
  app.
- The `session_id` cookie lives only in the shared `CookieManager`. It never enters story JSON,
  backups, diagnostics or logs, and is never shown. A refused paste must not overwrite a working
  saved session.
- Patreon copies are split off before the source merge, so they never count as removed source
  chapters.
- Copies always sit after every public chapter, so new public chapters never shift a public
  chapter's index. They are never queued for download.
- A copy is removed only after the public chapter that replaces it has downloaded, so there is never
  a gap. A bookmark on a removed copy moves to the public chapter.
- The public sync always finishes, whatever the Patreon step does.
- The link is user-owned: a link change during a sync wins over the sync's result.
- New story and chapter fields stay optional with defaults so older data loads.

## Known limits (accepted)

- Patreon's web API is undocumented and may change.
- Only text posts are read; chapters shipped as PDF or DOCX attachments are not.
- An all-posts link can still take another novel's post with the same title prefix and continuing
  numbers, or an announcement titled like a chapter (`210 - Q&A`).
- New copies do not appear in the Updates list, which tracks undownloaded chapters.
- TTS resume positions on a removed copy are not remapped.
