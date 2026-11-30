# Imports from Add story

Adding a story from a link (Add story, or Import novel in the source browser) runs as a background
import, not as a fetch tied to the screen. The import is listed under the Add story form with its
progress until the story is in the library, and it survives leaving the screen, leaving the app,
and the app closing.

The reason is Ranobes. Its table of contents shows 25 chapters a page, and the site locks a device
out for about an hour once it reads too fast, so the source's request budget is 75 requests in 15
minutes with 3 seconds between them. A novel of several thousand chapters needs hundreds of pages
and so takes many minutes, during which a lockout or a check could formerly end the fetch and lose
every page it had read; the next attempt started again from page 1 and spent the budget on the same
pages.

## What an import shows

Each card on Add story shows:

- the story's title once the novel page is read (its link before that) and the source;
- the chapter-list page and the chapters found against the source's totals ("Page 12 of 49 ·
  300 of 1,224 chapters") with a progress bar;
- what it is doing: the source's status line; a wait for the source's request limit with the time
  it ends; a source check that needs the user; or the error that stopped it;
- Pause, Resume or Retry, Verify access, and Remove (Remove discards the pages read).

While an import runs, a foreground service (`StoryImportForegroundService`, `dataSync`) keeps the
process alive and shows the same progress in a notification on the Downloads channel; a tap opens
Add story. How an import ended reaches the user on screen (an import that finishes while Add story
is open with nothing else importing opens the story, as a single fetch did; otherwise a toast) or,
while the app is away, as a notification: the story added (tap opens it), or a check or failure
(tap opens Add story).

## Resuming from the last page

`operations/StoryImports` owns the imports on the process scope and persists them, with the pages
each has read, through `data/storage/StoryImportStore` in `filesDir/story_imports` (beside the
library root: imports are not library data, backups do not carry them, and a restore does not
replace them). Each run installs a `source/ChapterListCheckpoint` in the coroutine context around
the normal sync, so neither the sync engine nor any provider signature changed. A provider that
reads its chapter list page by page looks the checkpoint up and:

- reads a page it already saved instead of fetching it (page 1 included: its counts are the
  snapshot later pages are checked against, and a chapter published since only pushes chapters to
  later pages, where the seam filter drops the repeat);
- saves each page it fetches, one small file a page;
- reports pages and chapters read;
- sends page requests through the checkpoint's request gate, which shows a budget wait longer than
  5 seconds as waiting until a given time instead of a status line that stops moving;
- discards the saved pages and fails the attempt, so the next one reads afresh, when consecutive
  pages show the list changed between them by a page's worth of new chapters or any deleted one
  (either would leave chapters no page holds), or when the pages no longer add up to the total;
- reads on to a new last page when the list grew onto one since page 1 was saved.

Ranobes is the provider that does this today. Others run through the same import and show their
status lines, but read their list in one go. Saved pages older than a week are read again.

## Rules

- One import runs per source at a time; the others queue. Imports from one source share its
  request budget, so running two only slows both.
- A Cloudflare challenge or a request lockout (`SourceAccessBlockedException`) stops the import as
  needing verification. Verify access opens the in-app solver on the import's page; once it passes
  and the app returns, the import resumes from the page it stopped on.
- Imports that were running when the process ended come back paused ("Stopped when the app
  closed"); nothing restarts them unasked.
- Pausing cancels the run after the request in flight. Every change a run makes checks that it is
  still the import's run, so a cancelled run unwinding beside the resumed one cannot write over it.
- `imports.json` is written by one background writer, always with the latest list; nothing is
  written before the saved list was read.
- Outcomes that end while the app is away are notified (one notification a story) and shown again
  when the app returns, so a refused notification loses nothing.
- A story's import is keyed by its story id, so adding the same link again resumes the import
  instead of starting a second one.
- Sync from the story page and Updates do not use a checkpoint and behave as before.
- Activity log events (`sync` category): `import_started`, `import_paused`, `import_resumed`,
  `import_removed`, `import_blocked`, `import_failed`, `import_finished`.
