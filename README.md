# Webnovel Archiver for Android

A local-first Android app for downloading, archiving, and reading webnovels offline. Built with native Kotlin. Requires Android 8.0 or newer.

## Main features

- Five destinations: **Library**, **Updates**, **Listen**, **Downloads** and **Settings**, on a bottom bar (or a side rail on a foldable's inner screen), with the playing chapter docked above them.
- Offline reading with saved progress, images, and background chapter downloads.
- Listening with sentence highlighting, per-story resume, and a choice of voice: any installed TTS app, or the built-in neural voices Kokoro v1.0 and Phonon.
- Pre-generated narration: chapter audio is generated in full in the background before it plays, so playback never waits on the voice model. Built-in voices can also run on your own computers over Wi-Fi or Tailscale (`scripts/narration-server`), several times faster than the phone. Audio is stored as compressed AAC (about 30 MB per hour).
- New-chapter tracking with a next-release estimate per novel, plus library tabs, search, filters, author views and popularity trends.
- Trending: novels whose Patreon, readers, views or rating are rising right now.
- Background story imports that respect site request limits and can be paused, verified through a site check, and resumed, even after the app closes.
- Local folder import: each subfolder or book file (EPUB, text or PDF, with on-device text recognition for scanned PDFs) becomes a novel. Pictures come along: EPUB images show in the reader, and a PDF's pictures are cut out of their pages while the page's words stay text for reading and listening. Rename a novel from its ⋮ menu when the file gives it the wrong title; syncing keeps the name.
- EPUB export, text cleanup, and full library backup and restore.
- A shareable diagnostics export for troubleshooting.
- Patreon early-access chapters through your own account.
- Optional AI cover art with six previewable styles including Veiled Light, synopses, character lists and portraits with your own OpenRouter API key, with cost tracking. When a model's content filter refuses a novel, the app says so and offers to rerun the job with another model.

## Install

Download the APK from the [latest release](https://github.com/vinicius741/Webnovel-Archiver-Android/releases/latest) and open it on your Android device. Allow installation from your browser if prompted.

To update, use **Settings → App Updates**. *Download update* opens the new APK in your browser; install it over the existing app to keep your library.

To try upcoming changes, install **Webnovel Archiver Beta** from a [prerelease](https://github.com/vinicius741/Webnovel-Archiver-Android/releases). It is a separate app with its own icon and library, so it installs beside the stable app. See the [beta track](docs/release/build-and-publish.md#beta-track).

## Development

Open `android/` in Android Studio. You need JDK 17 and Android SDK platform 37. From the repository root:

```bash
android/gradlew -p android :app:assembleDebug                   # debug build
android/gradlew -p android :app:lintKotlin :app:ci              # per-change gate
android/gradlew -p android :app:lintKotlin :app:releaseCheck    # release gate
```

Debug, release and beta builds have separate app IDs and libraries. For signing and publishing, see the [release guide](docs/release/build-and-publish.md).

### Code layout

Android Views, Kotlin coroutines, OkHttp, Jsoup, and file-based JSON storage. Packages under `android/app/src/main/java/com/vinicius741/webnovelarchiver/`:

| Packages | Purpose |
|----------|---------|
| `app/`, `navigation/` | Startup, shared dependencies, navigation, and the per-screen model store |
| `operations/` | Work several screens start and watch: sync, cleanup, EPUB and AI progress, listen starts |
| `feature/`, `ui/` | Screens (a screen model plus a View renderer each), the app shell, shared widgets, and theme |
| `domain/`, `data/` | Models, domain rules, persistence, and backups |
| `source/`, `sync/`, `download/` | Site providers (including the Local folder source), story updates, and the download queue |
| `tts/`, `narration/`, `epub/`, `cleanup/`, `ai/` | Playback, generated chapter audio, export, text cleanup, and AI generation |
| `appupdate/`, `notification/`, `perf/`, `platform/` | App updates, notifications, debug performance tracking, and shared WebView safety settings |

## Documentation

- [Documentation index](docs/README.md) for feature details and architecture notes.
- [Adding a source](docs/sources/adding-a-source.md) for new novel sites.
- [Offline testing](docs/qa/offline-simulation.md) for testing without live sites or API charges.
