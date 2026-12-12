# UI v3 design

The visual reference for new screens is the v3 prototype in `design/prototypes/v3-restructured/`.

## Shell and navigation

- `AppShell` owns the gesture-bar inset under its bottom shelf. Screens never pad for it.
- A selection mode calls `setNavigationSuppressed(true)` while its action bar shows.
- Story-page tabs switch with `navigator.replace`, so Back leaves the story instead of walking
  through tabs.

## Components

- Color meaning: gold primary; copper secondary for Patreon, generation and lateness; sage
  tertiary for done. The reading bookmark uses the ivory `bookmark` color, never red.
- Menus and pickers are bottom sheets (`showBottomSheet`). Confirmations stay dialogs.
- Tapping a cover opens the full-screen viewer (`showCoverViewer`).

## Owner preferences (binding for new UI)

- Use −/+ steppers with exact entry (`makeStepper`, `stepperRow`) instead of sliders or
  preset-only choices. For example, a per-site download delay must be settable without presets.
  Only playback seek bars stay sliders.
- Show covers whole, never cropped. The AI cover comparison must be large enough to judge: side
  by side, plus the full-screen viewer.
- On the foldable's inner display, the navigation rail goes on the right edge, under the thumb.
- Floating buttons and bars must never cover scrolling content.
- Keep Now Playing's "Now reading" sentence card.
