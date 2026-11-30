# Documentation Index

Long-form documentation for the Webnovel Archiver Android app. Documents are grouped
by subject — one folder per topic. When adding a new document, place it in the folder
for its subject; create a new folder only if the subject does not already have one.
Keep this index current whenever the set of documents changes.

## Folders

### `ai/`

OpenRouter generation and decision-model evidence selection through the same API key for the native app.

| File | Description |
|------|-------------|
| `ai-description-generation.md` | AI-generated novel descriptions: user flow, settings/key handling, cost controls, `ai/` package map, and how to extend the layer to more generators. |
| `ai-cover-generation.md` | AI-generated cover art: the Cover tab (cover strip, prompt box), the app-wide job chip that leads back to running/finished jobs, cached decision-model passage selection through OpenRouter, two-stage generation (text model writes the image prompt, image model paints it), cover storage/revert and WebP compaction, EPUB embedding, and full-backup shipping of generated covers (re-encoded to WebP, stored uncompressed in the ZIP). |
| `ai-characters.md` | The Characters tab: free on-device name counting, the one text-model call that builds the character list, per-character portrait evidence (decision-model scan of the chapters that name them; the lead reuses the cover scan), portrait prompts in the cover's art style, storage and cost. |
| `ai-cost-tracking.md` | Exact OpenRouter receipt capture, device-local per-request history and aggregates, live current-key counters, preview cost labels, and privacy/backup behavior. |

### `architecture/`

Codebase-wide reviews, audits, and refactoring records covering the native Kotlin app
under `android/`.

| File | Description |
|------|-------------|
| `activity-log.md` | Persistent activity log: what syncs, downloads, library changes, backups, network access, warnings and crashes record, 7-day file retention outside the storage root, the Settings → Share Activity Logs export format, and privacy rules. |
| `architecture-plan-2026-11-21.md` | Plan for the screen layer, implemented through Phase 3: guardrail checks and a slimmer `AGENTS.md`, `operations/StoryOperations`, and per-screen models with View renderers; includes the Gemini 4 Neon and Fable 5.2 reviews, the worth-it verdict, what is deliberately not done (Compose, Room, Media3, modules), a progress log per migrated screen, and the result with the remaining work. Supersedes Phases 4–6 of the 2026-10-06 roadmap. |
| `full-backup-format.md` | Full-backup ZIP layout and manifest versions: version 1 (explicit `chapterFiles`) and version 2 (compact, chapter index derived from the library and `missingContent`), the streaming reader and writer, validation rules, and size/heap measurements. |
| `implicit-state-machines-2026-11-07.md` | Static inventory of 75 implicit and partially explicit workflow boundaries, their state fields, transitions, source locations, and refactoring priorities. |
| `simplification-roadmap-2026-10-06.md` | Structural simplification roadmap with checklists: file-cap and planning-rule cleanup, one AI job pipeline, generic settings documents, screen architecture (Compose or per-screen controllers), Room for library/queue, and TTS on Media3; includes baseline measurements and a progress log. |
| `ui-v3-design.md` | The v3 "Restructured" UI: five destinations, the app shell (docked mini player, bottom bar or right-hand rail), story-page tabs, badges, palette, bottom sheets, steppers, whole covers, and the owner feedback that shaped it. |
| `ui-spacing.md` | Shared spacing scale, form layout defaults, concise control copy, and foldable visual checks for new screens and dialogs. |
| `simplification-implementation-handoff-2026-09-07.md` | Implementation plan and execution record for simpler cover controls, shared manual sync and AI notifications, in-place AI progress, and the bounded immutable source-state pilot; includes regression tests and emulator evidence. |
| `simplification-continuation-prompt-2026-09-08.md` | Coding-agent continuation prompt with implemented changes, passing validation, remaining emulator QA, and compatibility constraints. |
| `performance-reliability-review-2026-09-04.md` | Static review of the native app with 30 prioritized reliability and performance recommendations, effort estimates, and acceptance checks. All 30 recommendations (R01–R30) are implemented on branch `perf-reliability-review-2026-09-04`; the doc's header records per-item implementation notes. |
| `performance-tracking.md` | Local performance tracking for the debug app: debug-gated in-app recorder (`perf/` package), host runner (`scripts/perf/perf_runner.py`) with cold-start/navigation/scroll scenarios, frame/jank/memory evidence, advisory baselines, metric definitions, methodology, and caveats. |
| `code-simplification-audit-2026-07-31.html` | Current repository-wide simplification audit with 40 prioritized deletion, function-merging, state-consolidation, UI-structure, and tooling opportunities, including Kotlin examples and preservation guardrails. |
| `product-architecture-review-2026-07-09.html` | Current product-wide architecture review covering stability, maintainability, runtime validation, prioritized findings, and an implementation roadmap. |
| `project-improvement-audit.md` | Current static audit of speed, reliability, and maintainability gaps with prioritized recommendations (Markdown source, refreshed 2026-07-08). |
| `project-improvement-audit.html` | Legacy HTML rendering of the original audit for easier reading and navigation; use the Markdown source for the refreshed current version. |
| `refactoring-large-files.md` | Record of the large-file decomposition (Sources, AppStorage, DetailsScreen, TextCleanup), marked complete. |
| `metric-trends.md` | Per-novel metric Trends feature: snapshot capture on sync, retention/downsampling, JSON history-store layout, and the Trends screen. |
| `trending.md` | The library-wide Trending screen: the signals, decayed (Reddit-style) heat with a baseline discount, per-signal scaling so Patreon can't dominate, the caught-up bookmark filter, the screen layout, and the tuning constants. |
| `source-metadata-opportunity-audit-2026-07-31.html` | Source-by-source audit of missing public novel metadata across Royal Road, Scribble Hub, SpaceBattles, and FanFiction.net, with retrieval paths and prioritized implementation guidance. |

### `msc-for-me-chat/`

Reverse-engineering research for the MSC for Me cruise app's free ship-Wi-Fi guest chat,
aimed at building a custom UI on the same backend.

| File | Description |
|------|-------------|
| `protocol-research-2026-11-10.md` | Static-analysis findings for `com.msccruises.mscforme`: ChatSDK/Smack XMPP stack, bootstrap-based server discovery, JSON-RPC 2.0 chat API (`msc.chat`), message stanza format, MUC groups, file transfer, integration recipe, and onboard verification checklist. |

### `cloudflare/`

Implementation record for keeping source sync and downloads reliable when a source
serves a browser challenge instead of content.

| File | Description |
|------|-------------|
| `source-reliability-implementation.md` | Current implemented architecture: source-wide pacing/circuit state, sticky and browser-only Chromium transport, what the hidden WebView presents to a site, typed render-outcome escalation with stall retry, circuit pausing (no queue drain), persisted reliability state, bulk preflight, retry semantics, the Downloads screen's per-site verification card with automatic resume, the shareable bypass event log, and reset behavior. |

### `tts/`

How the Text-to-Speech subsystem works, plus audits and evaluations.

| File | Description |
|------|-------------|
| `narration-pregeneration-plan.md` | Pre-generated narration: why chapters are generated before they play, the pack format and atomic publication, the background queue and service (Doze, `specialUse`), keep-ahead, the playback gate, the screens, and the two-model review that shaped it. |
| `narration-audio-compression.md` | How generated audio is stored compressed: the 2026-11-19/20 codec measurements on real Kokoro output (ViSQOL, PESQ, UTMOS; AAC-LC 64k chosen), the `WNAC` clip layout with stored codec delay, `AacNarrationCodec`, reuse without re-encoding, and the background conversion of older PCM packs. |
| `tts-audiobook-playback.md` | Audiobook-style playback: rendered audio pipeline, pacing, anchored positions and history, pause rules, context replay, controls, live-speech fallback, and what is still unverified. |
| `remote-narration-servers.md` | Generating Kokoro chapters on the owner's computers: measured speeds, the `scripts/narration-server` Rust server (one shared model in its own worker process, memory governor, Kokoro v1.0's reduced-precision fast path through OpenVINO, protocol, setup, launchd/systemd service), the app's client, in-flight generation, several computers sharing a chapter (`NarrationPlacePool`) with failover and an optional phone stand-in, the Generate on settings, and verification. |
| `narration-server-memory-plan.md` | Plan (2026-11-24, reviewed by Fable 5.2 and Gemini 4 Neon) for the narration server's idle memory (a worker process per model) and its memory ladder (free first, then fewer slots, stop last); what the journal showed about swap-driven stops. |
| `built-in-models.md` | The three built-in voice models (Kokoro v0.19, Kokoro v1.0, Phonon 31M): the 2026-11-16 listening test that chose them, measured speeds, `BuiltInModel`/`BuiltInEngines`, Phonon's JNA runtime and `libptts_ffi.so` build, no download needed when computers generate, and the Google-profile stand-in for live speech. |
| `kokoro-built-in-voices.md` | Built-in Kokoro neural voices: sherpa-onnx dependency, model download/verify/unpack, shared runtime, playback integration, the on-device speed test (generation speed, CPU/memory/thermal headroom, shareable report), native-code/R8 rules, licences, and emulator verification. |
| `tts-podcast-player.md` | The podcast-style TTS player: per-story resume memory (`tts_positions.json`), stop-vs-finish semantics, write cadence and crash loss, mini-player + Now Playing screens, chapter-skip transport, and lifecycle rules. |
| `tts-audit.html` | Read-only audit of the current TTS implementation against modern Android best practices, with a prioritized recommendation list. |
| `tts-media3-migration-evaluation.md` | Short evaluation recommending against a Media3 migration in the same change as the audio-focus/robustness fixes. |

### `qa/`

Emulator-based functional QA reports for the native Android app.

| File | Description |
|------|-------------|
| `dependency-update-2026-11-09.md` | Stable dependency audit (AGP 9.5.1, jsoup 1.24.1, Gradle 9.9.0), repair of the broken androidTest build plus stale/flaky device tests, pre-change verification of those failures, and local/emulator validation results. |
| `native-app-emulator-qa-2026-11-07.md` | Emulator QA and independent retest on 1.0.6-native: confirmed Trends player overlap and Patreon earnings inconsistency; Library count and AI Settings grouping are design observations; the AI key finding was retracted and the banner observation remains unconfirmed. Evidence in `assets/qa-2026-11-07/`. |
| `dev-launch.md` | Debug-only cold-start hooks for agent QA (dev launch screen tokens, dev library report, dev full-backup restore) and the Fold7 emulator hardware profile and multi-display screenshot rules. |
| `offline-simulation.md` | Offline agent QA commands, scenario catalog, timing/hold controls, disposable storage, fail-closed networking, reports, replay fixtures, and validation. |
| `offline-simulation-plan.md` | Original design and options for offline agent QA, with implementation references. |
| `pre-release-review-2026-11-06.md` | Review since 1.0.4-native, Patreon link fix, cleanup instrumentation updates, passing host checks, and emulator coverage blocked by a stale device session. |
| `dependency-update-2026-10-25.md` | Stable dependency audit, MPAndroidChart 4 migration, and local/emulator validation results. |
| `native-app-emulator-qa-2026-08-27.html` | Full-screen dogfood & UX pass with self-contained screenshot/video evidence: 4 P2 findings (cold-start spinner with transient 24–84s degradation, opaque full-backup feedback + .tmp leak, AI Controls complexity overload, free-text Voice & Speech fields) and 8 P3 polish items; clean crash sweep; all prior regressions still fixed. |
| `qa-2026-08-27-fix-plan.md` | Analysis of the 2026-08-27 QA findings with prioritized fix proposals per finding (code sites included), the shipped F2 full-backup fixes, and an execution order for F1/F3/F4 and the P3 batch. |
| `native-app-emulator-qa-2026-07-21.html` | Debug-APK emulator QA pass covering Library, Queue, Settings, Updates, Add Story, Details, Reader, TTS, EPUB, and regression verification (0 issues found, fully stable). |
| `native-app-emulator-qa-2026-07-31.html` | Broad debug-APK emulator QA with live followed-story sync, partial-story download, valid Add Story import, TTS, EPUB, backup, and four ranked findings with screenshot evidence. |
| `native-app-emulator-qa-2026-07-09.html` | Debug-APK emulator QA covering local library, reader, TTS, settings, EPUB, and empty-state flows; records one P2 reader-settings navigation issue. |

### `release/`

How releases reach installed apps.

| File | Description |
|------|-------------|
| [build-and-publish.md](release/build-and-publish.md) | Local release builds, signing setup, GitHub Actions secrets, publishing, installation troubleshooting, and the side-by-side beta track (separate app ID, name, and icon; beta versioning; the any-branch beta prerelease workflow). |
| `in-app-updates.md` | Update checks against GitHub Releases: Settings → App Updates, throttled startup check and prompt, stable and beta update channels, the release-notes `versionCode` marker, the browser download hand-off, and why the app no longer installs APKs itself (Google Play Protect). |

### `sources/`

Provider architecture and the workflow for extending supported novel sites.

| File | Description |
|------|-------------|
| `adding-a-source.md` | Stable source descriptors, URL matching, parsing/fetching hooks, registration, fixtures, compatibility rules, and validation checklist for a new provider. |
| `local-folder.md` | The Local source: the Mihon-style folder layout, how EPUB, PDF, TXT, Markdown and HTML become chapters, `details.json` and covers, `local://` ids, automatic reading after import and rescan, and emulator QA of the folder picker. |
| `ao3.md` | AO3 imports, chapter identity, metadata, access limits, and provider validation. |
| `royal-road-notices.md` | How Royal Road's injected anti-piracy notices are found by their markup, measurements from a real library, download and manual cleanup behavior, the warning if the markup changes, and the per-paragraph classes dropped from stored chapters and backups. |
| `sufficient-velocity.md` | Sufficient Velocity imports, main threadmarks and RSS sync, shared XenForo reader downloads, separate source IDs, and access limits. |
| `resumable-imports.md` | Imports from Add story and the source browser: the background import list with page and chapter progress, pause, resume and Verify access, the foreground service and notifications, and the saved chapter-list pages (`ChapterListCheckpoint`) that let a long Ranobes import resume after a pause, a source check or the app closing. |
| `ranobes.md` | Ranobes imports from novel or chapter links, the paginated table of contents and its completeness checks, one-page update checks, metadata and counter mapping, chapter text cleanup, access limits, and the former ranobes.top address that resolves to the same novels. |
| `removed-from-source-chapters.md` | Downloaded chapters a source stops listing: how sync keeps them in reading order, the Details label/filter/discard UI, EPUB inclusion, and the one-time fold of legacy archive snapshots into their live novels. |
| `patreon-early-access.md` | Patreon early-access chapters: the guided Firefox sign-in (Google included) with one-tap `session_id` paste, sign-in prompts on the novel page, per-novel collection or all-posts links, the post-sync Patreon step, title matching, and retiring copies once the public chapter downloads. |
