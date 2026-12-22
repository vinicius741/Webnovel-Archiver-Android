# Sources, network and Cloudflare

Also covers `feature/browser/` and Patreon early access.

## Network and Cloudflare

- Third-party login and credential flows go through Custom Tabs, never an in-app WebView. `CloudflareSolveActivity` is only for Cloudflare challenges.
- After a challenge, that host's pages go through the Chromium transport. Do not replay the browser's clearance through OkHttp: the TLS fingerprint differs and the site rejects it.
- Battery: a hidden WebView's page keeps running scripts until the WebView is destroyed (`onPause()` does not stop them), so `CloudflareWebViewSolver` closes each one after two idle minutes. Give any new hidden WebView an end too.
- A render that stalls with no challenge showing must not open the manual-verification circuit.

## Adding or changing a source

- Follow `docs/sources/adding-a-source.md`. No source-name or host switches outside the provider's `SourceDescriptor`.
- Code that lists websites uses `SourceRegistry.web()`. Branch on `descriptor.isLocal`, never on a source id.
- SpaceBattles and Sufficient Velocity share `XenForoProvider`, but keep their ID prefixes and descriptors separate: stored stories depend on them. Only SpaceBattles does Story Library enrichment.

## Patreon

- Patreon is not a `SourceProvider`; early-access copies only supplement a source story. They are split off before the source merge so they never read as removed source chapters, and they are never queued for download.
- Persist only measured Patreon data. Derive every dollar figure at render (`PatreonEarningsPlanning`) so formula changes apply to old snapshots.
- Patreon stats belong to the creator: stories with the same `creatorKey` share them. Do not rewrite per-story metric files to merge them.
- The Patreon `session_id` lives only in `CookieManager`. Never persist, back up, log or display it.
- In QA, never enter the session id for the user, tap Sign out on the Patreon account screen, or paste into it.

## Local source

- Parsing stays pure and JVM-tested. Only `AndroidPdfPages` and `SafLocalLibraryFiles` touch Android.
- Chapter ids must not change for an unchanged file. That is why OCR text is cached by content hash and ML Kit uses the bundled model, not the self-updating Play services one.

## Royal Road notices and markup

- Stripping a notice empties the marker `<span>` instead of removing it, so later cleanups still recognize the chapter.
- The sentence list still runs on every chapter; it holds non-notice entries too. Keep the one-pass `candidatesIn` prefilter: one regex or substring search per entry per chapter made cleanup 6-30x slower.
- A `chapterMarkupCompactor` must leave reader, TTS, EPUB and cleanup output unchanged and must never touch the notice marker's classes.
