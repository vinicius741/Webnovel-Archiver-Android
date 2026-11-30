# Ranobes

Ranobes (`ranobes.net`) is registered as `ranobes` through `RanobesProvider`. The Add Story
picker, source settings, library filters, and download scheduler discover it through
`SourceRegistry`.

## Imports and chapters

Paste a novel page such as
`https://ranobes.net/novels/752990-reincarnated-as-a-fox-with-system-v71134.html`. Three more
kinds of address import the same novel, so following one from any of its pages never creates a
second book:

- the same page at the site root,
  `https://ranobes.net/752990-reincarnated-as-a-fox-with-system-v71134.html`, which is where the
  site's own breadcrumbs point (the site redirects it to `/novels/`);
- a chapter page,
  `https://ranobes.net/reincarnated-as-a-fox-with-system-v71134-752990/3440587.html`, which names
  its novel in its path. Importing one adds the whole novel, from its first chapter;
- either of them on the site's former address, such as
  `https://ranobes.top/novels/752990-reincarnated-as-a-fox-with-system-v71134.html`. The app treats
  it as the `ranobes.net` link and makes every request to `ranobes.net`.

Tracking parameters and fragments are discarded. The slug is kept as submitted: the site redirects
a wrong slug to the novel's page by id. The table of contents (`/chapters/<id>/`), its `/first`
shortcut, a bare `/novels/<id>.html` (a 404 on the site), tags, and catalog pages are not
importable.

Story IDs are `ranobes_<novel-id>` and chapter IDs are `ranobes_<chapter-id>`.

## Chapter lists

The novel page lists only the newest 25 chapters. The complete list is the table of contents at
`/chapters/<id>/`, which the site renders in the browser from JSON embedded in each page
(`script#chapters-data`), newest first and about 25 chapters to a page: a 1,220-chapter novel spans
49 pages. Every page repeats the page count, the total number of chapters, and its own page
number, and the provider relies on those three values.

- A full sync reads every page. It gives up rather than return a short list, which the merge would
  treat as the author having deleted every chapter it never read: it fails when the list runs past
  400 pages (10,000 chapters), when a page is not the one that was requested, or when fewer
  chapters were read than the site says exist. A chapter published while the pages are being read
  repeats at the seam between two pages and is kept once.
- An import from Add story saves each page as it reads it, so a pause, a source check or the app
  closing costs nothing already read and the import resumes from the next page
  ([resumable-imports.md](resumable-imports.md)).
- An update check reads the novel page and the first page of the list, so it costs two requests
  whatever the novel's length. The list arrives newest first and is returned oldest first, as the
  sync's latest-chapter merge requires. If the table of contents is blocked, the novel page's own
  list answers instead; its dates are relative ("2 months ago") and stay estimates until the next
  full sync.

Chapter dates are UTC. The site prints them without a zone, but its `<time datetime>` element
carries `+00:00` for the same clock time.

## Metadata

The novel page supplies the title, the author list (joined with commas), the cover, and the
synopsis with the catalog line the site appends to every synopsis removed. Genres and "events"
become the story's tags. The `Translation` row (`/tags/status-trs/`) becomes the publication
status, and its text is kept as the source status: it says whether chapters keep arriving here,
while `Status in COO` describes the original, which can be finished while the translation runs.
`Active` reads as ongoing, `Completed` as completed and `Inactive` as on hiatus. A page without a
translation row falls back to `Status in COO` (`Ongoing` or `Completed`). Any other wording leaves
the publication status to the one already stored.

| On the page | Stored as |
|-------------|-----------|
| Views, which the page calls unique views | `READERS` |
| Total views, which cover all chapters | `TOTAL_VIEWS` |
| Total comments, else the novel page's own Comments | `COMMENTS` |
| The count under the rating | `RATINGS` |
| Bookmarks | `BOOKMARKS` |
| The rating headline (`4`, `3.9`) | the score, as displayed |

The site separates thousands with spaces (`264 706`), where the shared counter reader would stop,
so the provider reads its own. The rating breakdown is published as percentages rather than
counts, so no rating distribution is stored. The page has no word count.

## Chapter text

The reader receives the chapter body as HTML with its formatting kept and its illustrations'
addresses made absolute. The advertisements the site injects between paragraphs are removed, as
are scripts, the title, the navigation, and the comments. A chapter page without a body, or with
an empty one, fails the download instead of saving a placeholder.

## Network and access

Requests keep 3 seconds apart within a budget of 75 every 15 minutes, and a `429` or `503` is
retried once through the sources' shared back-off. A first import of a 1,220-chapter novel is 50
requests. The site locked a device out after 94 requests in 12 minutes, so a novel of more than
about 1,800 chapters waits for the budget partway through its first import; Add story shows that
wait and the time it ends.

The site sits behind DDoS-Guard, not Cloudflare. The novel, table-of-contents and chapter pages
read for this integration on 24 November 2026, requested with the app's mobile User-Agent, came
back without a challenge.

The site also runs its own image captcha ("If you are human, click on the similar image"), titled
`Just a moment...` and answered with a `503`. The app recognises it by that title and opens the
browser verification. Answering it sets a `vb_uam` pass cookie for about three days, bound to the
client IP and to the exact User-Agent that answered. The site's service worker
(`/service-worker.js`) makes every page navigation itself, and a WebView applies an assigned
User-Agent to the page but never to its service workers. With the rewritten Chrome string the
answer was accepted and the navigation that followed, sent by the service worker with the
WebView's own string, got a new captcha, so verification looped forever while Chrome passed.
Ranobes therefore uses `SourceUserAgentMode.WEBVIEW`: the page, the service worker and OkHttp all
send the WebView's own User-Agent, and one pass covers all of them. Diagnosed on 25 November 2026
by replaying the WebView's cookies: the same pass returned the novel page with the page's
User-Agent and the captcha with the service worker's.

Guests can read everything a download needs. The novel's external links are hidden until sign-in,
so a Ranobes novel never picks up a Patreon link from its page and one has to be entered by hand.
No account-login flow is implemented.

`ranobes.top` is the site's former address. It still serves the same catalog under its own address,
behind Cloudflare. It is registered so that links to it import, but the app sends no request to it:
a link on it resolves to the same `ranobes.net` page and story ID, so a novel imported from either
address is one book.

## Validation

Synthetic fixtures under `src/test/resources/fixtures/ranobes/` keep the public site's novel,
table-of-contents, and chapter structure with invented content. `RanobesProviderTest` covers URL
ownership and normalization, the former address and the requests a link on it leads to, metadata
and counters, status, chapter-list order, dates and stable ids, incomplete and withheld lists, the
seam duplicate, the one-page update check and its fallback, the latest-chapter merge against the
stored novel, chapter text cleanup, and malformed pages.

The same parser was run over novel, table-of-contents, and chapter pages downloaded from the site
on 24 November 2026, and its output was compared with those pages. On 25 November 2026 the former
address was asked for a novel page, the same page at its root, and a chapter page, once each. It
answered without a Cloudflare challenge: the novel and chapter pages carry the markup this
integration reads, under the same paths, and the root form redirects to `/novels/`, as on
`ranobes.net`.

On 24 November 2026 the release gate (`:app:lintKotlin :app:releaseCheck`) passed with this
change, 2,128 unit tests among them, and the offline `sources-all` scenario passed on the
`webnovel_api36` debug build: it imported the seven provider fixtures and downloaded 16 chapters,
the three Ranobes chapters among them. The Add Story picker, the library card, the Details page,
and the reader were checked on the inner and the cover displays.

On 25 November 2026 the gate passed again with the former address registered, 2,129 unit tests
among them. On the same emulator its link was then pasted into Add Story in an offline session.
The fixture novel was imported from the `ranobes.net` pages, the session recorded no request to
`ranobes.top` and none denied, and importing the novel again from its `ranobes.net` link left one
book in the library.

Not run: an import from either address through the app against the live site. Live site checks
need an explicit request.
